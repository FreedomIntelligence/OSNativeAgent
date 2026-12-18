"""Common evaluator-only stage assembly and admission; no subject implementation.

Adapters supply public trajectory/delivery projections. App state comes only
from the common live collector, never from a world-injection receipt overlay.
The returned evidence must never be passed to a subject as an observation.
"""
from __future__ import annotations

import copy
from typing import Any, Mapping

from .measurement_contract import MeasurementContractError, inspect_snapshot, require_snapshot
from .user_channel_evidence import attach_user_channel


def finalize_stage(snapshot: dict[str, Any], *, contract=None, at_ms=None, strict_delivery=True):
    """Finalize an owned stage in place, preserving the native capture ordering."""
    if 'world_postcondition_evidence' in snapshot.get('evaluator', {}):
        raise MeasurementContractError('Injection receipt overlay cannot be retained as a task snapshot')
    attach_user_channel(snapshot)
    if contract:
        validate = require_snapshot if strict_delivery else inspect_snapshot
        snapshot['evaluator']['measurement_delivery_validation'] = validate(
            contract, snapshot, at_ms=at_ms, delivery=True)
    return snapshot


def assemble_stage(live: Mapping[str, Any], *, stage: Mapping[str, Any],
                   public_evidence: Mapping[str, Any], contract=None, at_ms=None):
    """Join a live capture with an adapter's public evidence without App writes."""
    allowed = {'stage_trajectory', 'scenario_trajectory', 'user_deliveries',
               'user_interactions', 'native_user_receiver', 'native_delivery_receiver',
               'user_channel', 'environment_capture', 'observed_at_ms'}
    if set(public_evidence) - allowed:
        raise MeasurementContractError('Adapter attempted to supply non-public evaluator state')
    snapshot = copy.deepcopy(dict(live))
    if not isinstance(snapshot.get('agent'), dict):
        raise MeasurementContractError('Live capture has no stage evidence container')
    snapshot['agent']['stage'] = copy.deepcopy(dict(stage))
    snapshot.setdefault('evaluator', {}).update(copy.deepcopy(dict(public_evidence)))
    return finalize_stage(snapshot, contract=contract, at_ms=at_ms)
