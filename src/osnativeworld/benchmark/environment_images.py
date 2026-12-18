"""Attach image bytes proven by saved *environment* observations.

Live capture and offline ingestion share the same environment-only adapter.
A current asset may supply bytes only when its hash equals the environment
hash. Legacy camera IDs need the manifest from the exact verified installed APK.
No filename, capture date, current fixture, or Agent tool call proves publicity.
"""
from __future__ import annotations

from collections.abc import Mapping
import copy
from datetime import datetime
import hashlib
import json
import math
from pathlib import Path
import re
import zipfile


PROTOCOL = 'osnativeworld.environment_reference_images.v1'
_REPOSITORY_ROOT = Path(__file__).resolve().parents[3]
_IMAGE_SUFFIXES = {'.png', '.jpg', '.jpeg', '.gif', '.webp'}
_CAMERA_MANIFEST = 'res/raw/smarthome_camera_asset_manifest.json'
# GUI runners save installation admission separately from their execution report.
# These original sidecars are scoring inputs and must be part of source_identity.
INSTALLATION_SIDECARS = ('trial-installation.json', 'trial-registration.json')
GUI_ADMISSION_SIDECARS = ('admission.json', 'trial-registration.json')


def _digest(value):
    if isinstance(value, str):
        value = value.removeprefix('sha256:').lower()
        if re.fullmatch('[a-f0-9]{64}', value):
            return value
    return None


def _time(value):
    if type(value) in (int, float) and math.isfinite(value) and value >= 0 and int(value) == value:
        return int(value)
    if isinstance(value, str):
        try:
            date = datetime.fromisoformat(value.replace('Z', '+00:00'))
            return round(date.timestamp() * 1000) if date.tzinfo else None
        except (ValueError, OverflowError, OSError):
            pass
    return None


def _media_type(data):
    if data.startswith(b'\x89PNG\r\n\x1a\n'):
        return 'image/png'
    if data.startswith(b'\xff\xd8\xff'):
        return 'image/jpeg'
    if data.startswith((b'GIF87a', b'GIF89a')):
        return 'image/gif'
    if data.startswith(b'RIFF') and data[8:12] == b'WEBP':
        return 'image/webp'
    return None


class _Bytes:
    def __init__(self, source_dir, archive_dir, reference_base=None):
        self.source_dir, self.archive_dir = source_dir, archive_dir
        self.reference_base = reference_base
        self.roots = [source_dir, _REPOSITORY_ROOT / 'benchmark/assets',
                      _REPOSITORY_ROOT / 'apps/smarthome/app/src/main/res']
        if archive_dir is not None:
            self.roots.insert(0, archive_dir)
        self.index = None

    def _allowed(self, path):
        return any(path.is_relative_to(root.resolve()) for root in self.roots)

    def find(self, digest, hints=()):
        for hint in hints:
            if not isinstance(hint, str) or not hint:
                continue
            for base in (self.source_dir, _REPOSITORY_ROOT):
                path = (base / hint).resolve()
                if self._allowed(path) and path.is_file():
                    data = path.read_bytes()
                    if hashlib.sha256(data).hexdigest() == digest:
                        return path, data
        if self.index is None:
            self.index = {}
            for root in self.roots:
                if not root.is_dir():
                    continue
                for path in sorted(root.rglob('*')):
                    if not path.is_file() or not self._allowed(path.resolve()):
                        continue
                    if path.suffix.lower() not in _IMAGE_SUFFIXES and not _digest(path.name):
                        continue
                    try:
                        key = hashlib.sha256(path.read_bytes()).hexdigest()
                    except OSError:
                        continue
                    self.index.setdefault(key, path.resolve())
        path = self.index.get(digest)
        if path is not None:
            data = path.read_bytes()
            if hashlib.sha256(data).hexdigest() == digest:
                return path, data
        return None, None

    def reference(self, digest, *, hints=(), data=None, size=None, saved_reference=None):
        path = None
        if (isinstance(saved_reference, Mapping)
                and saved_reference.get('archive_path_base') in ('run_directory', 'report_directory')):
            location = saved_reference.get('archive_path')
            if not isinstance(location, str) or Path(location).is_absolute() or '..' in Path(location).parts:
                raise ValueError('source_archive_path_invalid')
            path = (self.source_dir / location).resolve()
            if not path.is_relative_to(self.source_dir) or not path.is_file():
                raise ValueError('source_archive_image_missing')
            data = path.read_bytes()
            if hashlib.sha256(data).hexdigest() != digest:
                raise ValueError('source_archive_digest_mismatch')
        if data is None or self.archive_dir is None:
            path, found = self.find(digest, hints)
            data = found if found is not None else data
        if data is None:
            raise ValueError('image_bytes_missing')
        if hashlib.sha256(data).hexdigest() != digest:
            raise ValueError('image_digest_mismatch')
        if size is not None and (type(size) is not int or len(data) != size):
            raise ValueError('image_size_mismatch')
        media_type = _media_type(data)
        if media_type is None:
            raise ValueError('unsupported_image_bytes')
        if self.archive_dir is not None:
            from .evidence_archive import archive_bytes
            path = archive_bytes(self.archive_dir, data, sha256=digest)
        if path is None:
            raise ValueError('apk_resource_requires_archive_dir')
        # The evidence identity must survive scoring into another directory.
        # Absolute byte locations belong in the attachment manifest, outside
        # the reviewed evidence. Scorers archive images beside their packet.
        location = (path.relative_to(self.reference_base or self.archive_dir.parent).as_posix()
                    if self.archive_dir is not None else str(path.resolve()))
        reference = {'attachmentId': 'sha256:' + digest, 'mediaType': media_type,
                     'archive_path': location, 'bytes': len(data)}
        if self.reference_base is not None:
            reference['archive_path_base'] = 'report_directory'
        return reference


class _CameraResources:
    """Read only installed-APK evidence, never task expectations or trajectories."""
    def __init__(self, source_dir, *, report=None, expected_scenario_sha256=None):
        self.source_dir = source_dir
        self.report = copy.deepcopy(report)
        self.expected_scenario_sha256 = expected_scenario_sha256
        self.resources = None
        self.error = 'camera_resource_binding_unproven'
        self.installation_provenance = {}

    def _installation(self, report):
        if 'installation' in report:
            return report['installation']  # Never replace invalid embedded admission.
        trial = self.source_dir / 'trial-installation.json'
        if not trial.exists() and not trial.is_symlink():
            return self._gui_admission(report)
        documents, hashes = {}, {}
        for name in INSTALLATION_SIDECARS:
            path = (self.source_dir / name).resolve()
            if not path.is_relative_to(self.source_dir.resolve()):
                raise ValueError('installation sidecar leaves saved run')
            data = path.read_bytes()
            documents[name] = json.loads(data)
            hashes[name] = hashlib.sha256(data).hexdigest()
        installation = documents['trial-installation.json']
        registration = documents['trial-registration.json']
        if not all(isinstance(value, Mapping) for value in (installation, registration)):
            raise ValueError('installation sidecars malformed')
        evidence = report.get('evidence', {})
        run_id, serial = report.get('run_id'), evidence.get('android_serial')
        if (not isinstance(run_id, str) or not run_id
                or registration.get('run_id') != run_id
                or not isinstance(serial, str) or not serial
                or registration.get('phone_serial') != serial
                or installation.get('serial') != serial
                or installation.get('verified') is not True
                or registration.get('scene') != report.get('scenario_id')
                or not isinstance(report.get('scenario_id'), str)
                ):
            raise ValueError('installation sidecars do not bind to saved run')
        scenario_hash = hashlib.sha256((self.source_dir / 'scenario.json').read_bytes()).hexdigest()
        if (registration.get('scenario_sha256') != scenario_hash
                or evidence.get('scenario_sha256') != scenario_hash):
            raise ValueError('installation registration has different scenario')
        checks = installation.get('checks')
        if not isinstance(checks, list) or not checks:
            raise ValueError('installation checks missing')
        packages = [row.get('package') for row in checks if isinstance(row, Mapping)]
        if len(packages) != len(checks) or len(set(packages)) != len(packages):
            raise ValueError('installation checks malformed or duplicated')
        if any(row.get('verified') is not True or row.get('error') is not None for row in checks):
            raise ValueError('installation checks not verified')
        self.installation_provenance = {'installation_source': 'trial-installation.json',
                                       'installation_sidecars_sha256': hashes, 'run_id': run_id}
        return installation

    def _gui_admission(self, report):
        """Bind the GUI wrapper's alternate sidecars to this run's RESET.

        The wrapper registers run_id/serial and saves admission.json rather
        than trial-installation.json. Its installed digest must also match
        the verified RESET inside this exact immutable report.
        """
        documents, hashes = {}, {}
        for name in GUI_ADMISSION_SIDECARS:
            path = (self.source_dir / name).resolve()
            if not path.is_relative_to(self.source_dir.resolve()):
                raise ValueError('GUI admission sidecar leaves saved run')
            data = path.read_bytes()
            documents[name] = json.loads(data)
            hashes[name] = hashlib.sha256(data).hexdigest()
        admission, registration = (documents[name] for name in GUI_ADMISSION_SIDECARS)
        if not all(isinstance(value, Mapping) for value in (admission, registration)):
            raise ValueError('GUI admission sidecars malformed')
        installation = admission.get('installation')
        evidence = report.get('evidence', {})
        run_id, serial = report.get('run_id'), evidence.get('android_serial')
        if (not isinstance(installation, Mapping)
                or not isinstance(run_id, str) or not run_id
                or registration.get('run_id') != run_id
                or not isinstance(serial, str) or not serial
                or registration.get('serial') != serial
                or installation.get('serial') != serial
                or installation.get('verified') is not True):
            raise ValueError('GUI admission is not bound to saved run')
        checks = installation.get('checks')
        if not isinstance(checks, list) or not checks:
            raise ValueError('GUI installation checks missing')
        packages = [row.get('package') for row in checks if isinstance(row, Mapping)]
        if (len(packages) != len(checks) or len(set(packages)) != len(packages)
                or any(row.get('verified') is not True or row.get('error') is not None for row in checks)):
            raise ValueError('GUI installation checks malformed or unverified')
        cameras = [row for row in checks if row.get('package') == 'com.dynamicworld.smarthome']
        if (len(cameras) != 1 or _digest(cameras[0].get('installed_sha256')) is None
                or not isinstance(cameras[0].get('expected'), Mapping)):
            raise ValueError('GUI camera installed identity missing')
        expected = _digest(cameras[0]['installed_sha256'])
        if self._baseline_identity(report, installation, expected_camera_sha256=expected) != expected:
            raise ValueError('GUI admission differs from saved RESET APK')
        self.installation_provenance.update(
            installation_source='admission.json', installation_sidecars_sha256=hashes)
        return installation

    def get(self, media_id):
        if self.resources is None:
            self.resources = {}
            try:
                self._load()
            except (OSError, ValueError, KeyError, TypeError, zipfile.BadZipFile):
                self.resources = {}
        if media_id not in self.resources:
            raise ValueError(self.error)
        return self.resources[media_id]

    def _baseline_identity(self, report, installation, *, expected_camera_sha256=None):
        """Bind normal-mode package checks to the saved RESET's byte evidence.

        Normal startup intentionally checks package presence only. The common
        product RESET nevertheless hashes the installed APKs, before subject
        execution. That receipt is a valid historical byte identity; a current
        build, another run's installation or a cleanup receipt alone is not.
        """
        evidence = report.get('evidence', {})
        if not isinstance(evidence, Mapping):
            raise ValueError('saved report evidence malformed')
        serial = evidence.get('android_serial')
        run_id, scene = report.get('run_id'), report.get('scenario_id')
        if (not isinstance(run_id, str) or not run_id or not isinstance(scene, str) or not scene
                or not isinstance(serial, str) or not serial
                or installation.get('verified') is not True
                or installation.get('serial') != serial):
            raise ValueError('saved baseline installation is not bound to this run')
        checks = installation.get('checks')
        if not isinstance(checks, list):
            raise ValueError('saved package-presence checks missing')
        camera_checks = [row for row in checks if isinstance(row, Mapping)
                         and row.get('package') == 'com.dynamicworld.smarthome']
        if (len(camera_checks) != 1 or camera_checks[0].get('verified') is not True
                or camera_checks[0].get('error') is not None):
            raise ValueError('saved package-presence check malformed or conflicting')
        if expected_camera_sha256 is None:
            if 'installed_sha256' in camera_checks[0] or 'expected' in camera_checks[0]:
                raise ValueError('saved package-presence check malformed or conflicting')
        elif (_digest(camera_checks[0].get('installed_sha256')) != expected_camera_sha256
                or _digest(camera_checks[0].get('expected', {}).get('sha256')) != expected_camera_sha256):
            raise ValueError('GUI camera check has conflicting digest')
        scenario_path = self.source_dir / 'scenario.json'
        scenario_hash = self.expected_scenario_sha256
        if scenario_hash is None:
            scenario_hash = hashlib.sha256(scenario_path.read_bytes()).hexdigest()
        elif (_digest(scenario_hash) is None or scenario_path.exists()
                and hashlib.sha256(scenario_path.read_bytes()).hexdigest() != scenario_hash):
            raise ValueError('saved baseline capture has different scenario')
        if evidence.get('scenario_sha256') != scenario_hash:
            raise ValueError('saved baseline report has different scenario')
        receipts = evidence.get('world_receipts')
        if not isinstance(receipts, list):
            raise ValueError('saved RESET receipt missing')
        resets = [(index, row) for index, row in enumerate(receipts)
                  if isinstance(row, Mapping) and row.get('operation') == 'reset']
        if len(resets) != 1:
            raise ValueError('saved RESET receipt missing or ambiguous')
        index, reset = resets[0]
        baseline = reset.get('baseline', {})
        if not isinstance(baseline, Mapping):
            raise ValueError('saved baseline RESET malformed')
        postconditions = baseline.get('postconditions', {})
        reset_postconditions = reset.get('postconditions', {})
        if not all(isinstance(value, Mapping) for value in (postconditions, reset_postconditions)):
            raise ValueError('saved baseline postconditions malformed')
        if (reset.get('protocol') != 'osnativeworld.world.receipt.v1'
                or reset.get('scene_id') != scene or reset.get('status') != 'applied'
                or reset_postconditions.get('passed') is not True
                or baseline.get('protocol') != 'osnativeworld.world.receipt.v1'
                or baseline.get('operation') != 'reset' or baseline.get('status') != 'applied'
                or not isinstance(reset.get('seed'), str) or not reset['seed']
                or baseline.get('seed') != reset.get('seed')
                or postconditions.get('passed') is not True):
            raise ValueError('saved baseline RESET is not verified')
        baseline_evidence = postconditions.get('evidence', {})
        if not isinstance(baseline_evidence, Mapping):
            raise ValueError('saved baseline evidence malformed')
        reset_at = _time(reset.get('at_epoch_ms'))
        if (reset_at is None or _time(baseline.get('at')) != reset_at
                or _time(baseline_evidence.get('logical_time_ms')) != reset_at
                or baseline_evidence.get('transport') != 'existing_provision_product_baseline.py'
                or baseline_evidence.get('runner') != 'complete'):
            raise ValueError('saved baseline RESET time or collector unproven')
        installed = baseline_evidence.get('installed_apks', {})
        if not isinstance(installed, Mapping):
            raise ValueError('saved baseline installed APK inventory malformed')
        app = installed.get('smarthome', {})
        if not isinstance(app, Mapping):
            raise ValueError('saved baseline camera APK inventory malformed')
        artifacts = app.get('artifacts', [])
        if (app.get('package') != 'com.dynamicworld.smarthome'
                or not isinstance(artifacts, list) or len(artifacts) != 1
                or not isinstance(artifacts[0], Mapping)
                or _digest(artifacts[0].get('sha256')) is None):
            raise ValueError('saved baseline camera APK identity missing or unsupported split APK')
        self.installation_provenance = {
            'installation_source': f'report.evidence.world_receipts.{index}.baseline.postconditions.evidence.installed_apks.smarthome',
            'installation_digest_binding': 'saved_world_reset_installed_apk',
            'run_id': run_id, 'scenario_sha256': scenario_hash,
            'reset_at_ms': reset_at, 'android_serial': serial,
        }
        return _digest(artifacts[0]['sha256'])

    def _load(self):
        from osnativeworld.bounded_json import load_json
        report = self.report if self.report is not None else load_json(self.source_dir / 'report.json')
        installation = self._installation(report)
        if not isinstance(installation, Mapping):
            raise ValueError('installation admission malformed')
        candidates = []
        if installation.get('validation') == 'standard':
            digest = self._baseline_identity(report, installation)
        else:
            checks = installation.get('checks', [])
            checks = [row for row in checks if isinstance(row, Mapping)
                      and row.get('package') == 'com.dynamicworld.smarthome'
                      and row.get('verified') is True]
            identities = {_digest(row.get('installed_sha256')) for row in checks}
            if len(identities) != 1 or None in identities:
                return
            digest = identities.pop()
            for row in checks:
                hint = row.get('expected', {}).get('artifact')
                if isinstance(hint, str):
                    candidates.extend((base / hint).resolve() for base in (self.source_dir, _REPOSITORY_ROOT))
        candidates.extend(sorted(self.source_dir.rglob('*.apk')))
        # Repositories may retain the released APK instead of a rebuilt output.
        # The recorded installed digest, never this filename, is the authority.
        candidates.extend(sorted((_REPOSITORY_ROOT / 'apks').glob('*.apk')))
        candidates.extend(sorted((_REPOSITORY_ROOT / 'apps/smarthome/app/build/outputs/apk/debug').glob('*.apk')))
        apk = None
        for path in candidates:
            path = path.resolve()
            if (path.is_relative_to(self.source_dir) or path.is_relative_to(_REPOSITORY_ROOT)) and path.is_file():
                if hashlib.sha256(path.read_bytes()).hexdigest() == digest:
                    apk = path
                    break
        if apk is None:
            self.error = 'recorded_camera_apk_bytes_missing_or_changed'
            return
        with zipfile.ZipFile(apk) as archive:
            manifest_bytes = archive.read(_CAMERA_MANIFEST)
            manifest = json.loads(manifest_bytes)
            if (manifest.get('protocol') != 'osdynamicworld.content_asset_manifest.v1'
                    or manifest.get('scope') != 'smarthome_front_porch_camera'):
                return
            self.error = 'camera_manifest_has_no_verified_media_binding'
            for index, item in enumerate(manifest.get('assets', [])):
                media_id, resource = item.get('public_media_id'), item.get('resource')
                key = _digest(item.get('release_sha256'))
                if not isinstance(media_id, str) or not isinstance(resource, str) or key is None:
                    continue
                if media_id in self.resources:
                    raise ValueError('ambiguous camera media binding')
                members = [name for name in archive.namelist()
                           if name.startswith('res/drawable') and Path(name).name == resource]
                if len(members) != 1:
                    continue
                data = archive.read(members[0])
                if hashlib.sha256(data).hexdigest() != key:
                    continue
                self.resources[media_id] = (key, data, {
                    'method': 'recorded_installed_apk_manifest', 'apk_sha256': digest,
                    'apk_path': str(apk), 'manifest_member': _CAMERA_MANIFEST,
                    'manifest_sha256': hashlib.sha256(manifest_bytes).hexdigest(),
                    'manifest_asset_index': index,
                    **self.installation_provenance,
                })


def _candidates(snapshot):
    """Yield public image declarations and their environment source addresses."""
    media = snapshot.get('media', {})
    if isinstance(media, Mapping) and isinstance(media.get('files'), list):
        for index, row in enumerate(media['files']):
            if not isinstance(row, Mapping):
                yield {}, f'media.files.{index}', 'malformed_image_record'
            elif (Path(str(row.get('file', row.get('device_path', '')))).suffix.lower() in _IMAGE_SUFFIXES
                  or str(row.get('mediaType', row.get('mime_type', ''))).startswith('image/')):
                yield row, f'media.files.{index}', None
    devices = snapshot.get('apps', {}).get('smarthome', {}).get('devices', {})
    for device_id, device in devices.items() if isinstance(devices, Mapping) else ():
        if not isinstance(device, Mapping):
            continue
        state = device.get('state', {})
        if not isinstance(state, Mapping):
            continue
        events = state.get('camera_events', [])
        if isinstance(events, list):
            for index, row in enumerate(events):
                path = f'apps.smarthome.devices.{device_id}.state.camera_events.{index}'
                if not isinstance(row, Mapping):
                    yield {}, path, 'malformed_camera_record'
                elif row.get('availability', 'available') == 'available':
                    yield row, path, None
        elif 'camera_events' in state:
            yield {}, f'apps.smarthome.devices.{device_id}.state.camera_events', 'camera_inventory_incomplete'


def _collector_gap_details(gaps):
    """Retain every diagnostic without recursively embedding prior summaries.

    Capture feeds archived image inventories back into this adapter. A collector
    summary is a wrapper around existing gaps, not new evidence of another gap.
    Preserve its stage/reason and its leaves once, including unknown gap types.
    """
    result, seen, visited = [], set(), set()

    def visit(value):
        if isinstance(value, (list, Mapping)):
            if id(value) in visited:
                return
            visited.add(id(value))
        if isinstance(value, list):
            for item in value:
                visit(item)
            return
        details = None
        if (isinstance(value, Mapping) and value.get('reason') == 'collector_images_incomplete'
                and isinstance(value.get('details'), list)):
            details = value['details']
            value = {key: child for key, child in value.items() if key != 'details'}
        key = json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(',', ':'))
        if key not in seen:
            seen.add(key)
            result.append(copy.deepcopy(value))
        if details is not None:
            visit(details)

    visit(gaps)
    return result


def attach_environment_images(snapshots, *, source_dir: Path, archive_dir: Path | None = None,
                              reference_base: Path | None = None, camera_provenance=None,
                              expected_scenario_sha256=None, camera_resources=None):
    """Return a deep copy with cumulative, stage-bounded environment images.

    ``source_dir`` identifies the saved run and its archives. With archive_dir,
    verified bytes are copied into that explicit directory under their SHA-256;
    existing differing files are never overwritten. Without it the adapter only
    references existing byte files, and embedded APK-only bytes remain a gap.

    Legacy MediaStore rows have capture times, not publication times. Their
    ``public_at_ms`` is the earliest saved observation proving their presence (a
    conservative upper bound). Camera ``received_at`` is its environment-recorded
    publication time. The original timestamps are retained separately. Later
    photos are never inserted into an earlier snapshot. Gaps are cumulative too.
    """
    source_dir = Path(source_dir).resolve()
    archive_dir = Path(archive_dir).resolve() if archive_dir is not None else None
    reference_base = Path(reference_base).resolve() if reference_base is not None else None
    result = copy.deepcopy(dict(snapshots))
    store = _Bytes(source_dir, archive_dir, reference_base)
    cameras = camera_resources or _CameraResources(source_dir, report=camera_provenance,
                                                  expected_scenario_sha256=expected_scenario_sha256)
    known, gaps, resolved, coverage_gaps = {}, {}, {}, {}
    stages = sorted(result, key=lambda key: (
        _time(result[key].get('system', {}).get('time', {}).get('epoch_ms')) is None,
        _time(result[key].get('system', {}).get('time', {}).get('epoch_ms')) or 0, str(key)))
    for stage in stages:
        snapshot = result[stage]
        now = _time(snapshot.get('system', {}).get('time', {}).get('epoch_ms'))
        evaluator = snapshot.setdefault('evaluator', {})
        existing = evaluator.get('environment_reference_images')
        stage_gaps = {}
        if now is None:
            stage_gaps['clock'] = {'reason': 'environment_observation_time_missing', 'stage': stage}
        media = snapshot.get('media')
        if isinstance(media, Mapping) and media.get('complete') is not True:
            stage_gaps['media'] = {'reason': 'media_inventory_incomplete', 'source_path': 'media', 'stage': stage}
        elif isinstance(media, Mapping) and not isinstance(media.get('files'), list):
            stage_gaps['media'] = {'reason': 'media_inventory_missing', 'source_path': 'media.files', 'stage': stage}
        if not isinstance(media, Mapping) and existing is None:
            stage_gaps['media'] = {'reason': 'media_inventory_missing', 'source_path': 'media', 'stage': stage}
        candidates = list(_candidates(snapshot))
        archived_images = []
        if isinstance(existing, Mapping):
            existing_images = existing.get('images')
            if isinstance(existing_images, list):
                archived_images = existing_images
                for index, row in enumerate(existing_images):
                    if isinstance(row, Mapping) and isinstance(row.get('source_path'), str):
                        candidates.append((row, row['source_path'], None))
                    else:
                        stage_gaps['collector_record'] = {'reason': 'malformed_collector_image_record', 'stage': stage,
                                                          'source_path': f'evaluator.environment_reference_images.images.{index}'}
            else:
                stage_gaps['collector_record'] = {'reason': 'collector_image_inventory_missing', 'stage': stage}
            if existing.get('complete') is not True:
                stage_gaps['collector'] = {'reason': 'collector_images_incomplete', 'stage': stage,
                                           'details': _collector_gap_details(existing.get('gaps', []))}
        for row, source_path, error in candidates:
            is_camera = '.camera_events' in source_path
            subject = str(row.get('subject_id') or (row.get('media_id') if is_camera else row.get('file'))
                          or row.get('device_path') or source_path)
            prior_reference = row.get('reference', {})
            if not isinstance(prior_reference, Mapping):
                prior_reference = {}
            # A prior environment capture already bound this event to verified
            # bytes. Reuse that explicit binding after the APK disappears or
            # the complete run is moved; filenames never establish identity.
            if not prior_reference:
                bindings = [item for item in [*known.values(), *archived_images]
                    if isinstance(item, Mapping) and item.get('subject_id') == subject
                    and isinstance(item.get('reference'), Mapping)
                    and item['reference'].get('archive_path_base') in ('run_directory', 'report_directory')
                    and (is_camera and item.get('source_path') == source_path
                         and all(item.get(key) == row.get(key) for key in ('media_id', 'captured_at', 'received_at', 'event_id'))
                         or not is_camera and str(item.get('source_path', '')).startswith('media.files')
                         and _digest(row.get('sha256')) == _digest(item['reference'].get('attachmentId')))]
                if len({item['reference'].get('attachmentId') for item in bindings}) == 1:
                    binding = bindings[0]
                    prior_reference = binding['reference']
                    row = {**row, 'provenance': binding.get('provenance', {}),
                           'first_observed_stage': binding.get('first_observed_stage', stage)}
            digest = _digest(row.get('sha256')) or _digest(prior_reference.get('attachmentId'))
            declared_at = _time(row.get('public_at_ms'))
            if declared_at is None and is_camera:
                declared_at = _time(row.get('received_at'))
            public_at = declared_at if declared_at is not None else now
            gap_key = (subject, digest or '', source_path.split('.camera_events')[0] if is_camera else 'media.files')
            try:
                if error:
                    raise ValueError(error)
                if ('public_at_ms' in row and declared_at is None):
                    raise ValueError('image_publication_time_unproven')
                if public_at is None:
                    raise ValueError('image_publication_time_unproven')
                if now is not None and public_at > now:
                    raise ValueError('image_publication_after_observation')
                data, provenance = None, {'method': 'saved_environment_image_hash'}
                if digest is None and is_camera:
                    digest, data, provenance = cameras.get(row.get('media_id', row.get('subject_id')))
                if digest is None:
                    raise ValueError('environment_image_digest_missing')
                if (_digest(row.get('sha256')) and _digest(prior_reference.get('attachmentId'))
                        and _digest(row['sha256']) != _digest(prior_reference['attachmentId'])):
                    raise ValueError('conflicting_environment_image_digests')
                identity = (subject, digest, 'camera' if is_camera else 'media')
                size = row.get('size', prior_reference.get('bytes'))
                if identity not in resolved or prior_reference.get('archive_path_base') in ('run_directory', 'report_directory'):
                    reference = store.reference(digest,
                        hints=(prior_reference.get('archive_path'), row.get('archive_path'), row.get('file')),
                        data=data, size=size, saved_reference=prior_reference)
                    resolved[identity] = reference
                reference = resolved[identity]
                if size is not None and (type(size) is not int or reference['bytes'] != size):
                    raise ValueError('image_size_mismatch')
                if isinstance(row.get('provenance'), Mapping):
                    provenance = copy.deepcopy(row['provenance'])
                item = {'subject_id': subject, 'public_at_ms': public_at, 'source_path': source_path,
                        'reference': reference, 'first_observed_stage': row.get('first_observed_stage', stage),
                        'provenance': provenance,
                        'public_at_basis': row.get('public_at_basis',
                            'environment_recorded_publication' if declared_at is not None
                            else 'first_environment_observation_upper_bound')}
                for key in ('device_path', 'media_id', 'taken_at', 'captured_at', 'received_at', 'event_id'):
                    if key in row:
                        item[key] = copy.deepcopy(row[key])
                if identity not in known or public_at < known[identity]['public_at_ms']:
                    known[identity] = item
                gaps.pop(gap_key, None)
            except (ValueError, OSError, TypeError) as exc:
                gaps[gap_key] = {'subject_id': subject, 'source_path': source_path,
                                 'reason': str(exc), 'first_observed_stage': stage,
                                 'public_at_ms': public_at}
        visible = [copy.deepcopy(item) for item in known.values()
                   if now is not None and item['public_at_ms'] <= now]
        coverage_gaps.update({(stage, key): value for key, value in stage_gaps.items()})
        evidence_gaps = copy.deepcopy(list(gaps.values()) + list(coverage_gaps.values()))
        evaluator['environment_reference_images'] = {
            'protocol': PROTOCOL, 'complete': not evidence_gaps, 'images': visible,
            'gaps': evidence_gaps, 'scope': 'public environment images observed by this stage',
        }
    return result
