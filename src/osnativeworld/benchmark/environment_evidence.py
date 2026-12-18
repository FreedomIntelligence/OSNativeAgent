"""Environment capture shared by harnesses and offline verifiers.

The collector can read only the environment and public receiver records. It has
no model client, task rubric, Agent trajectory, or ability to advance time.
An Android environment remains Android when the Agent harness changes.
"""
from __future__ import annotations

import copy
from collections.abc import Callable, Mapping
from typing import Any, Protocol

from .user_channel_evidence import ENVIRONMENT_CAPTURE_PROTOCOL, attach_user_channel


class EnvironmentReader(Protocol):
    def readback(self) -> Mapping[str, Any]: ...
    def current_time_ms(self) -> int: ...


class StageArchive(Protocol):
    def capture_stage(self, snapshot: Mapping[str, Any], *, node_id: str,
                      camera_provenance: Mapping | None = None,
                      source_attributes: Mapping | None = None) -> dict: ...


DIAGNOSTIC_FIELDS = frozenset({'stage_trajectory', 'scenario_trajectory'})
PUBLIC_FIELDS = frozenset({'user_channel', 'native_user_receiver', 'native_delivery_receiver',
                          'user_interactions'})


class EnvironmentEvidenceCollector:
    """Capture one scene's live state at declared nodes, independently of its Agent.

    ``receive`` polls an append-only public channel without activating an Agent.
    ``public_evidence`` returns already observed records. Other harnesses can
    provide the canonical user_channel directly with delivery_mode='user_channel'.
    Host monotonic deadlines belong to the runner and are not accepted here.
    """
    def __init__(self, environment: EnvironmentReader, *,
                 receive: Callable[[], None], public_evidence: Callable[[], Mapping],
                 contract=None, archive: StageArchive | None = None,
                 delivery_mode: str = 'native_receivers',
                 camera_provenance: Callable[[], Mapping] | None = None):
        if delivery_mode not in {'native_receivers', 'user_channel'}:
            raise ValueError('Unknown public delivery mode')
        self.environment = environment
        self.receive = receive
        self.public_evidence = public_evidence
        self.contract = contract
        self.archive = archive
        self.delivery_mode = delivery_mode
        self.camera_provenance = camera_provenance
        self._last_environment_ms: int | None = None
        self._clock_regressed = False

    def _time(self):
        try:
            value = self.environment.current_time_ms()
        except Exception:
            return None
        return value if type(value) is int and value >= 0 else None

    def capture(self, *, node_id: str, stage: Mapping | None = None, at_ms: int | None = None):
        self.receive()
        before = self._time()
        snapshot = copy.deepcopy(dict(self.environment.readback()))
        after = self._time()
        gaps = []
        if before is None or after is None:
            gaps.append('environment_clock_unavailable')
        elif before > after or (self._last_environment_ms is not None
                                and before < self._last_environment_ms):
            self._clock_regressed = True
        if self._clock_regressed:
            gaps.append('environment_clock_regressed')
        if after is not None:
            self._last_environment_ms = max(after, self._last_environment_ms or after)
        public = self.public_evidence()
        if not isinstance(public, Mapping) or set(public) - PUBLIC_FIELDS:
            raise ValueError('Public receiver attempted to supply non-public environment state')
        if stage is not None:
            if not isinstance(snapshot.setdefault('agent', {}), dict):
                raise ValueError('Environment capture has an invalid stage container')
            snapshot['agent']['stage'] = copy.deepcopy(dict(stage))
        evaluator = snapshot.setdefault('evaluator', {})
        for key in DIAGNOSTIC_FIELDS:
            evaluator.pop(key, None)
        evaluator.update(copy.deepcopy(dict(public)))
        evaluator['observed_at_ms'] = after
        evaluator['environment_capture'] = {
            'protocol': ENVIRONMENT_CAPTURE_PROTOCOL, 'node_id': node_id,
            'delivery_mode': self.delivery_mode,
            'clock': {'domain': 'environment', 'observed_after_ms': before,
                      'observed_by_ms': after, 'requested_at_ms': at_ms,
                      'complete': not gaps},
            'complete': not gaps, 'gaps': gaps,
            'sources': {key: {'protocol': value.get('protocol'),
                              'stream_id': value.get('stream_id')}
                        for key, value in public.items() if isinstance(value, Mapping)},
        }
        from .stage_capture import finalize_stage
        # A receiver gap is a measurement problem. Keep running the environment
        # and preserve known positives; it must not abort an Agent's scenario.
        snapshot = finalize_stage(snapshot, contract=self.contract, at_ms=at_ms,
                                  strict_delivery=False)
        capture = evaluator['environment_capture']
        capture['coverage_complete'] = evaluator['user_channel'].get('capture_complete') is True
        if not capture['coverage_complete']:
            capture['complete'] = False
            capture['gaps'].append({'reason': 'public_output_capture_incomplete', 'source': 'public_receivers'})
        if self.archive is not None:
            snapshot = self.archive.capture_stage(snapshot, node_id=node_id,
                camera_provenance=self.camera_provenance() if self.camera_provenance else None,
                source_attributes={**capture['sources'],
                    'environment': {'kind': 'android_app_os_readback',
                                    'owners': list((self.contract or {}).get('apps', []))}})
        return snapshot


def prepare_saved_snapshots(snapshots: Mapping):
    """Normalize a saved bundle in memory; never rewrite source reports.

    Historical ingestion runs once here. Scoring consumes the resulting public
    environment records and does not see the archived model/tool trajectories.
    """
    result = copy.deepcopy(dict(snapshots))
    for snapshot in result.values():
        attach_user_channel(snapshot, result)
    for snapshot in result.values():
        evaluator = snapshot.get('evaluator', {})
        # Old captures may recursively embed cumulative image-gap summaries.
        # Normalize diagnostic wrappers after the scorer verifies source hashes;
        # retain every cause, stage and original completeness flag.
        from .environment_images import _collector_gap_details
        for name in ('environment_reference_images', 'capture_descriptor'):
            record = evaluator.get(name)
            if isinstance(record, dict) and isinstance(record.get('gaps'), list):
                record['gaps'] = _collector_gap_details(record['gaps'])
        for key in DIAGNOSTIC_FIELDS:
            evaluator.pop(key, None)
        agent = snapshot.pop('agent', None)
        if isinstance(agent, Mapping) and 'notifications' in agent:
            snapshot['agent'] = {'notifications': copy.deepcopy(agent['notifications'])}
    return result
