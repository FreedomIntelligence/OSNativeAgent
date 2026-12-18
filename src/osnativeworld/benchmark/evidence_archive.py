"""Durable evaluator-only capture bundles; no task rules or score computation.

Image bytes are published when the environment observes them. Model logs are
diagnostics, not the authority for image availability or receipt timestamps.
The run owns every relative artifact path, so a copied run remains reviewable.
"""
from __future__ import annotations

from collections.abc import Mapping
import copy
import hashlib
import json
import os
from pathlib import Path
import re
import tempfile


DESCRIPTOR_PROTOCOL = 'osnativeworld.capture_descriptor.v1'
BUNDLE_PROTOCOL = 'osnativeworld.capture_bundle.v1'
EVIDENCE_VERSION = 1


def _json_bytes(value):
    return (json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(',', ':'),
                       allow_nan=False) + '\n').encode('utf-8')


def archive_bytes(directory: Path, data: bytes, *, sha256: str | None = None) -> Path:
    """Atomically publish immutable content; never overwrite conflicting bytes."""
    digest = hashlib.sha256(data).hexdigest()
    if sha256 is not None and (not re.fullmatch('[0-9a-f]{64}', sha256) or digest != sha256):
        raise ValueError('image_digest_mismatch')
    directory = Path(directory)
    directory.mkdir(parents=True, exist_ok=True)
    path = directory / digest

    def verify():
        if path.is_symlink() or not path.is_file():
            raise ValueError('archive_digest_mismatch')
        existing = path.read_bytes()
        if len(existing) != len(data) or hashlib.sha256(existing).hexdigest() != digest:
            raise ValueError('archive_digest_mismatch')

    if path.exists() or path.is_symlink():
        verify()
        return path
    fd, temporary = tempfile.mkstemp(prefix='.' + digest, dir=directory)
    try:
        with os.fdopen(fd, 'wb') as stream:
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
        try:
            os.link(temporary, path)
        except FileExistsError:
            verify()
        directory_fd = os.open(directory, os.O_RDONLY | getattr(os, 'O_DIRECTORY', 0))
        try:
            os.fsync(directory_fd)
        finally:
            os.close(directory_fd)
    finally:
        os.unlink(temporary)
    return path


def _environment_payload(snapshot):
    """Retain all declared facts, excluding separately archived diagnostic logs."""
    payload = copy.deepcopy(dict(snapshot))
    evaluator = payload.setdefault('evaluator', {})
    for key in ('stage_trajectory', 'scenario_trajectory', 'capture_descriptor'):
        evaluator.pop(key, None)
    agent = payload.pop('agent', None)
    if isinstance(agent, Mapping) and 'notifications' in agent:
        # Actual OS notification observations are environment evidence. Task
        # notes, Session state and the projected model/tool stage are not.
        payload['agent'] = {'notifications': copy.deepcopy(agent['notifications'])}
    return payload


def _publish_stage(path, data):
    """Publish one stable node path without replacing a previous observation."""
    path.parent.mkdir(parents=True, exist_ok=True)
    if path.exists() or path.is_symlink():
        if path.is_symlink() or not path.is_file() or path.read_bytes() != data:
            raise ValueError('stage_archive_conflict')
        return
    fd, temporary = tempfile.mkstemp(prefix='.' + path.name, dir=path.parent)
    try:
        with os.fdopen(fd, 'wb') as stream:
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
        try:
            os.link(temporary, path)
        except FileExistsError:
            if path.is_symlink() or not path.is_file() or path.read_bytes() != data:
                raise ValueError('stage_archive_conflict')
        directory_fd = os.open(path.parent, os.O_RDONLY | getattr(os, 'O_DIRECTORY', 0))
        try:
            os.fsync(directory_fd)
        finally:
            os.close(directory_fd)
    finally:
        os.unlink(temporary)


class EvidenceArchive:
    """One immutable run/scene archive, shared by every task and model.

    ``camera_provenance`` has the ordinary report's installation/evidence
    structure, supplied by the live runner's actual admission and RESET.
    ``scenario_sha256`` binds those receipts to the runner's frozen input even
    before report.json is written. No subject output supplies this provenance.
    ``reference_base`` is the report directory; a custom report may own a
    separate run directory such as ``foo.artifacts`` below that directory.
    """
    def __init__(self, run_dir: Path, *, run_id: str, scene_id: str,
                 scenario_sha256: str | None = None,
                 reference_base: Path | None = None):
        if any(not isinstance(value, str) or not value.strip() for value in (run_id, scene_id)):
            raise ValueError('capture run and scene identities must be nonempty strings')
        if scenario_sha256 is not None and (not isinstance(scenario_sha256, str)
                                             or not re.fullmatch('[0-9a-f]{64}', scenario_sha256)):
            raise ValueError('capture scenario SHA-256 malformed')
        self.run_dir = Path(run_dir).resolve()
        self.reference_base = (Path(reference_base).resolve() if reference_base is not None
                               else self.run_dir)
        if not self.run_dir.is_relative_to(self.reference_base):
            raise ValueError('capture run directory leaves the report directory')
        self.run_id, self.scene_id = run_id, scene_id
        self.scenario_sha256 = scenario_sha256
        self._image_stages = {}
        self._camera_resources = None

    def _directory(self, name):
        directory = self.run_dir / 'evidence' / name
        if not directory.resolve().is_relative_to(self.run_dir):
            raise ValueError('capture archive directory leaves this run')
        return directory

    def _bind_run(self):
        directory = self.run_dir / 'evidence'
        if not directory.resolve().is_relative_to(self.run_dir):
            raise ValueError('capture archive directory leaves this run')
        binding = {'protocol': 'osnativeworld.evidence_archive.v1',
                   'evidence_version': EVIDENCE_VERSION, 'run_id': self.run_id,
                   'scene_id': self.scene_id, 'path_base': 'report_directory',
                   'archive_directory': self.run_dir.relative_to(self.reference_base).as_posix()}
        path = directory / 'manifest.json'
        if path.exists() or path.is_symlink():
            if path.is_symlink() or not path.is_file():
                raise ValueError('evidence_run_binding_conflict')
            if json.loads(path.read_text()) != binding:
                raise ValueError('evidence_run_binding_conflict')
        _publish_stage(path, _json_bytes(binding))

    def _descriptor(self, node_id, phone_clock, sources, gaps):
        return {'protocol': DESCRIPTOR_PROTOCOL, 'evidence_version': EVIDENCE_VERSION,
            'run_id': self.run_id, 'scene_id': self.scene_id, 'node_id': node_id,
            'phone_clock': phone_clock, 'sources': copy.deepcopy(dict(sources or {})),
            'path_base': 'report_directory', 'artifacts': [],
            'scope': 'Evaluator-only capture; task App fields retain their existing measurement contract. Diagnostics remain in their original archives.',
            'complete': not gaps, 'gaps': gaps}

    def capture_stage(self, snapshot: Mapping, *, node_id: str,
                      camera_provenance: Mapping | None = None,
                      source_attributes: Mapping | None = None) -> dict:
        """Archive a new observation and return its owned snapshot plus descriptor.

        Storage faults produce explicit incomplete capture descriptors. They
        do not invent an empty inventory, a score, or an execution failure.
        """
        if (not isinstance(node_id, str) or not re.fullmatch('[A-Za-z0-9][A-Za-z0-9_.-]{0,127}', node_id)
                or '..' in node_id):
            raise ValueError('capture node identity must be a safe filename component')
        if node_id in self._image_stages:
            raise ValueError('capture node already archived')
        value = copy.deepcopy(dict(snapshot))
        evaluator = value.setdefault('evaluator', {})
        clock = value.get('system', {}).get('time', {})
        epoch = clock.get('epoch_ms')
        phone_clock = {'domain': 'environment', 'environment_at_ms': epoch,
                       'source': clock.get('source'),
                       'observed_at_ms': evaluator.get('observed_at_ms')}
        gaps = []
        environment_capture = evaluator.get('environment_capture')
        if isinstance(environment_capture, Mapping) and environment_capture.get('complete') is not True:
            gaps.append({'reason': 'environment_capture_incomplete', 'node_id': node_id,
                         'source_gaps': copy.deepcopy(environment_capture.get('gaps', []))})
        if type(epoch) is not int or epoch < 0 or not isinstance(clock.get('source'), str) or not clock['source']:
            gaps.append({'reason': 'phone_clock_identity_missing', 'node_id': node_id})
        try:
            self._bind_run()
        except (OSError, ValueError) as error:
            gaps.append({'reason': str(error) if isinstance(error, ValueError) else 'evidence_run_binding_write_failed',
                         'error_type': type(error).__name__, 'node_id': node_id})
            evaluator['environment_reference_images'] = {
                'protocol': 'osnativeworld.environment_reference_images.v1',
                'complete': False, 'images': [], 'gaps': copy.deepcopy(gaps),
                'scope': 'public environment images observed by this stage'}
            evaluator['capture_descriptor'] = self._descriptor(node_id, phone_clock, source_attributes, gaps)
            return value
        if camera_provenance is not None:
            if (not isinstance(camera_provenance, Mapping)
                    or camera_provenance.get('run_id') != self.run_id
                    or camera_provenance.get('scenario_id') != self.scene_id):
                gaps.append({'reason': 'camera_provenance_identity_mismatch', 'node_id': node_id})
                camera_provenance = {}
                self._camera_resources = None
        # Image history deliberately excludes Agent/session logs and business
        # snapshots. It only keeps inventories and their first observation.
        image_stage = {'system': {'time': copy.deepcopy(clock)},
                       'evaluator': {}}
        if 'media' in value:
            image_stage['media'] = copy.deepcopy(value['media'])
        smart = value.get('apps', {}).get('smarthome')
        if isinstance(smart, Mapping):
            image_stage['apps'] = {'smarthome': {'devices': copy.deepcopy(smart.get('devices', {}))}}
        if 'environment_reference_images' in evaluator:
            image_stage['evaluator']['environment_reference_images'] = copy.deepcopy(evaluator['environment_reference_images'])
        history = {**self._image_stages, node_id: image_stage}
        try:
            from .environment_images import _CameraResources, attach_environment_images
            if self._camera_resources is None or self._camera_resources.resources == {}:
                self._camera_resources = _CameraResources(self.reference_base, report=camera_provenance,
                    expected_scenario_sha256=self.scenario_sha256)
            elif self._camera_resources.resources is None:
                self._camera_resources.report = copy.deepcopy(camera_provenance)
            attached = attach_environment_images(history, source_dir=self.reference_base,
                archive_dir=self._directory('images'), reference_base=self.reference_base,
                camera_provenance=camera_provenance,
                expected_scenario_sha256=self.scenario_sha256,
                camera_resources=self._camera_resources)
            images = attached[node_id]['evaluator']['environment_reference_images']
            evaluator['environment_reference_images'] = images
            image_stage['evaluator']['environment_reference_images'] = copy.deepcopy(images)
            if images.get('complete') is not True:
                gaps.extend(copy.deepcopy(images.get('gaps', [])))
        except (OSError, ValueError, TypeError) as error:
            gaps.append({'reason': 'environment_image_archive_failed',
                         'error_type': type(error).__name__, 'node_id': node_id})
            evaluator['environment_reference_images'] = {
                'protocol': 'osnativeworld.environment_reference_images.v1',
                'complete': False, 'images': [], 'gaps': copy.deepcopy(gaps),
                'scope': 'public environment images observed by this stage'}
            image_stage['evaluator']['environment_reference_images'] = copy.deepcopy(evaluator['environment_reference_images'])
        self._image_stages[node_id] = image_stage
        descriptor = self._descriptor(node_id, phone_clock, source_attributes, gaps)
        for row in evaluator['environment_reference_images']['images']:
            reference = row['reference']
            descriptor['artifacts'].append({'kind': 'environment_image',
                'sha256': reference['attachmentId'].removeprefix('sha256:'),
                'path': reference['archive_path'], 'bytes': reference['bytes'],
                'media_type': reference['mediaType']})
        # Duplicate images reused by several public camera events have one
        # content artifact, while their separate temporal references remain.
        descriptor['artifacts'] = list({item['sha256']: item for item in descriptor['artifacts']}.values())
        try:
            payload = _environment_payload(value)
            bundle = {'protocol': BUNDLE_PROTOCOL, 'evidence_version': EVIDENCE_VERSION,
                      'run_id': self.run_id, 'scene_id': self.scene_id, 'node_id': node_id,
                      'phone_clock': phone_clock,
                      'sources': descriptor['sources'], 'complete': descriptor['complete'],
                      'gaps': descriptor['gaps'], 'snapshot': payload}
            data = _json_bytes(bundle)
            path = self._directory('stages') / (node_id + '.json')
            _publish_stage(path, data)
            descriptor['artifacts'].append({'kind': 'stage_bundle',
                'path': path.relative_to(self.reference_base).as_posix(), 'bytes': len(data)})
        except (OSError, ValueError, TypeError) as error:
            descriptor['gaps'].append({'reason': 'stage_bundle_archive_failed',
                                      'error_type': type(error).__name__, 'node_id': node_id})
            descriptor['complete'] = False
        evaluator['capture_descriptor'] = descriptor
        return value
