from copy import deepcopy
import hashlib
import json
from pathlib import Path
import zipfile

import pytest

from osnativeworld.benchmark import environment_images as module


PNG = b'\x89PNG\r\n\x1a\nimmutable-environment-picture'
JPEG = b'\xff\xd8\xffimmutable-camera-picture'


def digest(data):
    return hashlib.sha256(data).hexdigest()


@pytest.fixture
def storage(tmp_path, monkeypatch):
    repository = tmp_path / 'repository'
    repository.mkdir()
    source = tmp_path / 'saved-run'
    source.mkdir()
    monkeypatch.setattr(module, '_REPOSITORY_ROOT', repository)
    return repository, source, tmp_path / 'new-archive'


def snapshot(at, files=(), *, camera_events=None):
    value = {'system': {'time': {'epoch_ms': at}}, 'media': {'complete': True, 'files': list(files)}}
    if camera_events is not None:
        value['apps'] = {'smarthome': {'devices': {'front_porch_camera': {
            'state': {'camera_events': camera_events}}}}}
    return value


def media_row(data=PNG, **updates):
    return {'file': 'public.png', 'device_path': 'Pictures/public.png',
            'sha256': digest(data), 'size': len(data), 'taken_at': 1, **updates}


def attach(stages, storage, *, archive=True):
    _, source, output = storage
    return module.attach_environment_images(stages, source_dir=source,
                                             archive_dir=output if archive else None)


def evidence(result, stage='final'):
    return result[stage]['evaluator']['environment_reference_images']


def test_current_asset_bytes_require_recorded_hash_and_do_not_mutate_saved_input(storage):
    repository, source, archive = storage
    assets = repository / 'benchmark/assets/example'
    assets.mkdir(parents=True)
    (assets / 'renamed.png').write_bytes(PNG)
    original = {'final': snapshot(100, [media_row()])}
    before = deepcopy(original)
    result = attach(original, storage)
    assert original == before
    value = evidence(result)
    assert value['complete'] is True
    image, = value['images']
    assert image['subject_id'] == 'public.png'
    assert image['source_path'] == 'media.files.0'
    assert image['public_at_ms'] == 100  # Capture time 1 does not prove public access.
    assert image['public_at_basis'] == 'first_environment_observation_upper_bound'
    assert image['reference']['attachmentId'] == 'sha256:' + digest(PNG)
    assert Path(image['reference']['archive_path']) == Path(archive.name) / digest(PNG)
    assert (archive / digest(PNG)).read_bytes() == PNG
    assert list(source.iterdir()) == []


def test_stage_order_and_disappearing_file_keep_history_without_future_leak(storage):
    _, source, _ = storage
    later = PNG + b'later'
    (source / 'first.png').write_bytes(PNG)
    (source / 'later.png').write_bytes(later)
    stages = {'final': snapshot(40), 'future': snapshot(30, [media_row(later, file='later.png')]),
              'early': snapshot(10, [media_row()]), 'between': snapshot(20, [media_row()])}
    result = attach(stages, storage)
    for stage in ('early', 'between'):
        assert [row['subject_id'] for row in evidence(result, stage)['images']] == ['public.png']
    assert [(row['subject_id'], row['public_at_ms']) for row in evidence(result)['images']] == [
        ('public.png', 10), ('later.png', 30)]


@pytest.mark.parametrize('recorded_hash', [None, '0' * 64])
def test_filename_or_agent_attachment_cannot_replace_environment_digest(storage, recorded_hash):
    _, source, _ = storage
    (source / 'public.png').write_bytes(PNG)
    row = media_row(sha256=recorded_hash)
    stages = {'final': snapshot(100, [row])}
    stages['final']['agent'] = {'tool_calls': [{'images': [{'attachmentId': 'sha256:' + digest(PNG)}]}]}
    value = evidence(attach(stages, storage))
    assert not value['complete'] and value['images'] == []
    assert value['gaps'][0]['reason'] == (
        'environment_image_digest_missing' if recorded_hash is None else 'image_bytes_missing')


def test_existing_corrupt_archive_is_reported_and_never_overwritten(storage):
    _, source, archive = storage
    (source / 'public.png').write_bytes(PNG)
    archive.mkdir()
    (archive / digest(PNG)).write_bytes(b'corruption')
    value = evidence(attach({'final': snapshot(100, [media_row()])}, storage))
    assert value['images'] == [] and value['gaps'][0]['reason'] == 'archive_digest_mismatch'
    assert (archive / digest(PNG)).read_bytes() == b'corruption'


def camera_apk(storage, *, changed_apk=False, changed_resource=False, duplicate_binding=False):
    repository, source, _ = storage
    apk = repository / 'apps/smarthome/app.apk'
    apk.parent.mkdir(parents=True)
    item = {'public_media_id': 'porch_still_01', 'resource': 'neutral.jpg', 'release_sha256': digest(JPEG)}
    manifest = {'protocol': 'osdynamicworld.content_asset_manifest.v1',
                'scope': 'smarthome_front_porch_camera',
                'assets': [item, item] if duplicate_binding else [item]}
    with zipfile.ZipFile(apk, 'w') as archive:
        archive.writestr('res/raw/smarthome_camera_asset_manifest.json', json.dumps(manifest))
        archive.writestr('res/drawable-nodpi-v4/neutral.jpg', b'wrong' if changed_resource else JPEG)
    key = digest(apk.read_bytes())
    (source / 'report.json').write_text(json.dumps({'installation': {'checks': [{
        'package': 'com.dynamicworld.smarthome', 'verified': True,
        'expected': {'sha256': key, 'artifact': 'apps/smarthome/app.apk'}, 'installed_sha256': key}]}}))
    if changed_apk:
        apk.write_bytes(b'different later build')
    return key


def camera_stage(at=100, **updates):
    return snapshot(at, camera_events=[{'media_id': 'porch_still_01', 'availability': 'available',
                                       'received_at': 90.0, 'captured_at': 10, **updates}])


def test_camera_reference_uses_old_installed_apk_manifest_and_saved_environment_event(storage):
    key = camera_apk(storage)
    stages = {'initial': snapshot(50, camera_events=[]), 'final': camera_stage()}
    value = evidence(attach(stages, storage))
    assert value['complete'] is True
    image, = value['images']
    assert image['subject_id'] == 'porch_still_01'
    assert image['public_at_ms'] == 90
    assert image['source_path'] == 'apps.smarthome.devices.front_porch_camera.state.camera_events.0'
    assert image['reference']['mediaType'] == 'image/jpeg'
    assert image['provenance']['apk_sha256'] == key
    assert image['provenance']['method'] == 'recorded_installed_apk_manifest'
    assert (storage[2].parent / image['reference']['archive_path']).read_bytes() == JPEG


def normal_camera_run(storage):
    """Normal admission checks presence; the common RESET records APK bytes."""
    key = camera_apk(storage)
    repository, source, _ = storage
    released = repository / 'apks/smarthome.apk'
    released.parent.mkdir()
    (repository / 'apps/smarthome/app.apk').rename(released)
    (source / 'scenario.json').write_text('{"scenario_id":"camera_test"}')
    receipt = {'protocol': 'osnativeworld.world.receipt.v1', 'operation': 'reset',
               'status': 'applied', 'scene_id': 'camera_test', 'seed': 'frozen',
               'at_epoch_ms': 0, 'postconditions': {'passed': True},
               'baseline': {'protocol': 'osnativeworld.world.receipt.v1', 'operation': 'reset',
                            'status': 'applied', 'seed': 'frozen', 'at': '1970-01-01T00:00:00Z',
                            'postconditions': {'passed': True, 'evidence': {
                                'logical_time_ms': 0, 'transport': 'existing_provision_product_baseline.py',
                                'runner': 'complete', 'installed_apks': {'smarthome': {
                                    'package': 'com.dynamicworld.smarthome',
                                    'artifacts': [{'path': '/data/app/original/base.apk', 'sha256': key}]}}}}}}
    report = {'run_id': 'saved-normal-run', 'scenario_id': 'camera_test',
              'installation': {'verified': True, 'validation': 'standard', 'serial': 'emulator-5558',
                               'checks': [{'package': 'com.dynamicworld.smarthome',
                                           'verified': True, 'error': None}]},
              'evidence': {'android_serial': 'emulator-5558',
                           'scenario_sha256': digest((source / 'scenario.json').read_bytes()),
                           'world_receipts': [receipt]}}
    (source / 'report.json').write_text(json.dumps(report))
    return key


def test_normal_camera_uses_same_run_reset_apk_hash_and_preserves_originals(storage):
    key = normal_camera_run(storage)
    _, source, _ = storage
    originals = {p: p.read_bytes() for p in source.iterdir()}
    value = evidence(attach({'initial': snapshot(50, camera_events=[]), 'final': camera_stage()}, storage))
    assert value['complete'] is True
    image, = value['images']
    assert image['public_at_ms'] == 90
    assert image['provenance']['apk_sha256'] == key
    assert image['provenance']['installation_digest_binding'] == 'saved_world_reset_installed_apk'
    assert image['provenance']['installation_source'] == (
        'report.evidence.world_receipts.0.baseline.postconditions.evidence.installed_apks.smarthome')
    assert (storage[2].parent / image['reference']['archive_path']).read_bytes() == JPEG
    assert all(p.read_bytes() == data for p, data in originals.items())


def test_normal_camera_can_find_digest_identical_workspace_build(storage):
    normal_camera_run(storage)
    repository, _, _ = storage
    directory = repository / 'apps/smarthome/app/build/outputs/apk/debug'
    directory.mkdir(parents=True)
    (repository / 'apks/smarthome.apk').rename(directory / 'app-debug.apk')
    assert evidence(attach({'final': camera_stage()}, storage))['complete'] is True


def test_normal_camera_rejects_release_symlink_outside_saved_run_and_repository(storage):
    normal_camera_run(storage)
    repository, source, _ = storage
    released = repository / 'apks/smarthome.apk'
    outside = source.parent / 'unproven-release.apk'
    released.rename(outside)
    released.symlink_to(outside)
    value = evidence(attach({'final': camera_stage()}, storage))
    assert not value['complete'] and value['images'] == []


@pytest.mark.parametrize('failure', [
    'other_scene', 'scenario_changed', 'other_device', 'unverified_installation',
    'unverified_presence', 'conflicting_hash_check', 'duplicate_presence', 'missing_reset',
    'duplicate_reset', 'unverified_reset', 'unverified_baseline', 'wrong_time',
    'wrong_seed', 'wrong_package', 'split_apk', 'wrong_digest', 'missing_apk',
    'malformed_baseline', 'malformed_inventory', 'cleanup_only',
])
def test_normal_camera_rejects_unbound_or_conflicting_historical_apk_proof(storage, failure):
    normal_camera_run(storage)
    repository, source, _ = storage
    path = source / 'report.json'
    report = json.loads(path.read_text())
    installation = report['installation']
    reset = report['evidence']['world_receipts'][0]
    baseline = reset['baseline']
    installed = baseline['postconditions']['evidence']['installed_apks']
    if failure == 'other_scene': reset['scene_id'] = 'another-scene'
    elif failure == 'scenario_changed': (source / 'scenario.json').write_text('{}')
    elif failure == 'other_device': installation['serial'] = 'emulator-5554'
    elif failure == 'unverified_installation': installation['verified'] = False
    elif failure == 'unverified_presence': installation['checks'][0]['verified'] = False
    elif failure == 'conflicting_hash_check': installation['checks'][0]['installed_sha256'] = '0' * 64
    elif failure == 'duplicate_presence': installation['checks'] *= 2
    elif failure == 'missing_reset': report['evidence']['world_receipts'] = []
    elif failure == 'duplicate_reset': report['evidence']['world_receipts'] *= 2
    elif failure == 'unverified_reset': reset['postconditions']['passed'] = False
    elif failure == 'unverified_baseline': baseline['postconditions']['passed'] = False
    elif failure == 'wrong_time': baseline['postconditions']['evidence']['logical_time_ms'] = 10
    elif failure == 'wrong_seed': baseline['seed'] = 'another-world'
    elif failure == 'wrong_package': installed['smarthome']['package'] = 'another.app'
    elif failure == 'split_apk': installed['smarthome']['artifacts'] *= 2
    elif failure == 'wrong_digest': installed['smarthome']['artifacts'][0]['sha256'] = '0' * 64
    elif failure == 'missing_apk': (repository / 'apks/smarthome.apk').unlink()
    elif failure == 'malformed_baseline': reset['baseline'] = []
    elif failure == 'malformed_inventory': baseline['postconditions']['evidence']['installed_apks'] = []
    elif failure == 'cleanup_only':
        report['cleanup'] = {'world': reset}
        report['evidence']['world_receipts'] = []
    path.write_text(json.dumps(report))
    value = evidence(attach({'final': camera_stage()}, storage))
    assert not value['complete'] and value['images'] == []



def gui_camera_run(storage):
    key = camera_apk(storage)
    _, source, _ = storage
    installation = json.loads((source / 'report.json').read_text())['installation']
    installation.update(verified=True, serial='emulator-5556')
    (source / 'scenario.json').write_text('{"scenario_id":"camera_test"}')
    scenario_hash = digest((source / 'scenario.json').read_bytes())
    report = {'run_id': 'original-gui-run', 'scenario_id': 'camera_test',
              'evidence': {'android_serial': 'emulator-5556', 'scenario_sha256': scenario_hash}}
    registration = {'run_id': report['run_id'], 'scene': report['scenario_id'],
                    'phone_serial': 'emulator-5556', 'scenario_sha256': scenario_hash}
    for name, value in [('report.json', report), ('trial-registration.json', registration),
                        ('trial-installation.json', installation)]:
        (source / name).write_text(json.dumps(value))
    return key


def test_gui_saved_installation_sidecars_bind_camera_without_changing_originals(storage):
    key = gui_camera_run(storage)
    _, source, _ = storage
    originals = {p: p.read_bytes() for p in source.iterdir()}
    value = evidence(attach({'final': camera_stage()}, storage))
    assert value['complete'] is True
    image, = value['images']
    assert image['provenance']['apk_sha256'] == key
    assert image['provenance']['installation_source'] == 'trial-installation.json'
    assert image['provenance']['installation_sidecars_sha256'] == {
        name: digest((source / name).read_bytes()) for name in module.INSTALLATION_SIDECARS}
    assert image['public_at_ms'] == 90
    assert (storage[2].parent / image['reference']['archive_path']).read_bytes() == JPEG
    assert all(p.read_bytes() == data for p, data in originals.items())


@pytest.mark.parametrize('failure', [
    'other_run', 'other_device', 'other_scene', 'scenario_changed',
    'unverified', 'wrong_apk', 'duplicate_checks', 'missing_package',
    'malformed', 'missing_sidecar', 'invalid_embedded', 'outside_sidecar',
])
def test_gui_camera_rejects_unbound_sidecars(storage, failure):
    gui_camera_run(storage)
    _, source, _ = storage
    reg_path, install_path = source / 'trial-registration.json', source / 'trial-installation.json'
    reg, install = json.loads(reg_path.read_text()), json.loads(install_path.read_text())
    if failure == 'other_run': reg['run_id'] = 'another-run'
    elif failure == 'other_device': install['serial'] = 'emulator-5554'
    elif failure == 'other_scene': reg['scene'] = 'another-scene'
    elif failure == 'scenario_changed': (source / 'scenario.json').write_text('{}')
    elif failure == 'unverified': install['verified'] = False
    elif failure == 'wrong_apk': install['checks'][0]['installed_sha256'] = '0' * 64
    elif failure == 'duplicate_checks': install['checks'] *= 2
    elif failure == 'missing_package': install['checks'] = []
    elif failure == 'malformed': install = []
    elif failure == 'invalid_embedded':
        report = json.loads((source / 'report.json').read_text())
        report['installation'] = {'checks': []}
        (source / 'report.json').write_text(json.dumps(report))
    reg_path.write_text(json.dumps(reg))
    install_path.write_text(json.dumps(install))
    if failure == 'missing_sidecar': install_path.unlink()
    elif failure == 'outside_sidecar':
        target = source.parent / 'unbound-installation.json'
        target.write_bytes(install_path.read_bytes())
        install_path.unlink()
        install_path.symlink_to(target)
    value = evidence(attach({'final': camera_stage()}, storage))
    assert not value['complete'] and value['images'] == []


def test_saved_scoring_identity_tracks_installation_sidecars(storage, monkeypatch):
    monkeypatch.syspath_prepend(str(Path(__file__).resolve().parents[1] / 'scripts'))
    from score_saved_batch import source_identity
    gui_camera_run(storage)
    _, source, _ = storage
    identity = source_identity(source / 'report.json', source / 'scenario.json')
    assert set(module.INSTALLATION_SIDECARS) <= identity['saved_fixtures'].keys()
    path = source / 'trial-installation.json'
    path.write_text(path.read_text() + '\n')
    assert source_identity(source / 'report.json', source / 'scenario.json') != identity


def gui_wrapper_camera_run(storage):
    key = normal_camera_run(storage)
    _, source, _ = storage
    path = source / 'report.json'
    report = json.loads(path.read_text())
    installation = report.pop('installation')
    installation.pop('validation')
    installation['checks'][0].update(installed_sha256=key, expected={'sha256': key})
    path.write_text(json.dumps(report))
    (source / 'admission.json').write_text(json.dumps({'installation': installation}))
    (source / 'trial-registration.json').write_text(json.dumps({
        'run_id': report['run_id'], 'serial': installation['serial']}))
    return key


def test_gui_wrapper_admission_uses_exact_run_reset_and_binds_score_identity(storage, monkeypatch):
    key = gui_wrapper_camera_run(storage)
    _, source, _ = storage
    originals = {p: p.read_bytes() for p in source.iterdir()}
    value = evidence(attach({'final': camera_stage()}, storage))
    assert value['complete'] is True
    image, = value['images']
    assert image['provenance']['apk_sha256'] == key
    assert image['provenance']['installation_source'] == 'admission.json'
    assert image['provenance']['installation_sidecars_sha256'] == {
        name: digest((source / name).read_bytes()) for name in module.GUI_ADMISSION_SIDECARS}
    assert all(p.read_bytes() == data for p, data in originals.items())
    monkeypatch.syspath_prepend(str(Path(__file__).resolve().parents[1] / 'scripts'))
    from score_saved_batch import source_identity
    identity = source_identity(source / 'report.json', source / 'scenario.json')
    assert 'admission.json' in identity['saved_fixtures']
    path = source / 'admission.json'
    path.write_text(path.read_text() + '\n')
    assert source_identity(source / 'report.json', source / 'scenario.json') != identity


@pytest.mark.parametrize('failure', [
    'other_run', 'other_device', 'wrong_admission_digest', 'wrong_reset_digest',
    'unverified', 'duplicate_checks', 'missing_reset', 'scenario_changed',
    'outside_sidecar', 'invalid_embedded', 'invalid_trial_installation',
])
def test_gui_wrapper_admission_rejects_unbound_or_conflicting_evidence(storage, failure):
    gui_wrapper_camera_run(storage)
    _, source, _ = storage
    report = json.loads((source / 'report.json').read_text())
    admission = json.loads((source / 'admission.json').read_text())
    registration = json.loads((source / 'trial-registration.json').read_text())
    if failure == 'other_run': registration['run_id'] = 'another-run'
    elif failure == 'other_device': registration['serial'] = 'another-phone'
    elif failure == 'wrong_admission_digest': admission['installation']['checks'][0]['installed_sha256'] = '0' * 64
    elif failure == 'wrong_reset_digest':
        report['evidence']['world_receipts'][0]['baseline']['postconditions']['evidence'][
            'installed_apks']['smarthome']['artifacts'][0]['sha256'] = '0' * 64
    elif failure == 'unverified': admission['installation']['verified'] = False
    elif failure == 'duplicate_checks': admission['installation']['checks'] *= 2
    elif failure == 'missing_reset': report['evidence']['world_receipts'] = []
    elif failure == 'scenario_changed': (source / 'scenario.json').write_text('{}')
    elif failure == 'invalid_embedded': report['installation'] = {'checks': []}
    elif failure == 'invalid_trial_installation': (source / 'trial-installation.json').write_text('{}')
    (source / 'report.json').write_text(json.dumps(report))
    (source / 'trial-registration.json').write_text(json.dumps(registration))
    (source / 'admission.json').write_text(json.dumps(admission))
    if failure == 'outside_sidecar':
        target = source.parent / 'outside-admission.json'
        (source / 'admission.json').rename(target)
        (source / 'admission.json').symlink_to(target)
    value = evidence(attach({'final': camera_stage()}, storage))
    assert value['complete'] is False and value['images'] == []


@pytest.mark.parametrize('failure', ['changed_apk', 'changed_resource', 'duplicate_binding', 'no_report'])
def test_camera_current_manifest_or_unbound_bytes_cannot_replace_historical_proof(storage, failure):
    kwargs = {failure: True} if failure != 'no_report' else {}
    camera_apk(storage, **kwargs)
    _, source, _ = storage
    (source / 'neutral.jpg').write_bytes(JPEG)
    if failure == 'no_report':
        (source / 'report.json').unlink()
    value = evidence(attach({'final': camera_stage()}, storage))
    assert value['complete'] is False and value['images'] == []
    assert value['gaps'][0]['subject_id'] == 'porch_still_01'


def test_camera_embedded_bytes_need_explicit_destination_when_no_loose_copy(storage):
    camera_apk(storage)
    value = evidence(attach({'final': camera_stage()}, storage, archive=False))
    assert value['gaps'][0]['reason'] == 'apk_resource_requires_archive_dir'
    _, _, archive = storage
    assert not archive.exists()


def test_future_collector_references_work_without_agent_or_raw_media_inventory(storage):
    _, source, _ = storage
    image = source / digest(PNG)
    image.write_bytes(PNG)
    stages = {'final': {'system': {'time': {'epoch_ms': 100}}, 'evaluator': {
        'environment_reference_images': {'complete': True, 'images': [{
            'subject_id': 'public-photo', 'public_at_ms': 50, 'source_path': 'media.files.0',
            'reference': {'attachmentId': 'sha256:' + digest(PNG), 'archive_path': str(image)}}]}}}}
    value = evidence(attach(stages, storage))
    assert value['complete'] is True and value['images'][0]['public_at_ms'] == 50


def test_missing_one_image_keeps_explicit_subject_gap_and_does_not_certify_subset(storage):
    _, source, _ = storage
    (source / 'public.png').write_bytes(PNG)
    value = evidence(attach({'final': snapshot(100, [media_row(), media_row(PNG + b'absent', file='missing.png')])}, storage))
    assert not value['complete'] and len(value['images']) == 1
    assert value['gaps'][0]['subject_id'] == 'missing.png'


def test_unlocated_or_future_publication_is_never_exposed_to_a_past_stage(storage):
    _, source, _ = storage
    (source / 'public.png').write_bytes(PNG)
    result = attach({'future': snapshot(100, [media_row(public_at_ms=200)]),
                     'unlocated': snapshot(None, [media_row()])}, storage)
    assert not evidence(result, 'future')['images']
    assert not evidence(result, 'unlocated')['images']
    assert any(row['reason'] == 'environment_observation_time_missing'
               for row in evidence(result, 'unlocated')['gaps'])


def test_unavailable_camera_frame_is_not_public_image(storage):
    value = evidence(attach({'final': camera_stage(availability='unavailable')}, storage))
    assert value['complete'] is True and value['images'] == []


def test_missing_inventory_is_not_repaired_by_later_complete_snapshot(storage):
    early = snapshot(10)
    del early['media']['files']
    result = attach({'early': early, 'final': snapshot(20)}, storage)
    assert evidence(result)['complete'] is False
    assert evidence(result)['gaps'][0]['stage'] == 'early'
    assert evidence(result)['gaps'][0]['reason'] == 'media_inventory_missing'


def test_cached_image_does_not_mask_inconsistent_later_environment_size(storage):
    _, source, _ = storage
    (source / 'public.png').write_bytes(PNG)
    result = attach({'first': snapshot(10, [media_row()]),
                     'final': snapshot(20, [media_row(size=999)])}, storage)
    assert evidence(result)['complete'] is False
    assert evidence(result)['gaps'][0]['reason'] == 'image_size_mismatch'


def test_repeated_attachment_preserves_environment_provenance_and_publication_bounds(storage):
    camera_apk(storage)
    once = attach({'final': camera_stage()}, storage)
    twice = attach(once, storage)
    assert evidence(once) == evidence(twice)


def test_conflicting_environment_hashes_are_rejected(storage):
    _, source, _ = storage
    (source / 'public.png').write_bytes(PNG)
    row = media_row(reference={'attachmentId': 'sha256:' + '0' * 64})
    value = evidence(attach({'final': snapshot(100, [row])}, storage))
    assert not value['complete'] and value['images'] == []
    assert value['gaps'][0]['reason'] == 'conflicting_environment_image_digests'


def test_malformed_collector_record_becomes_explicit_gap(storage):
    state = snapshot(100)
    state['evaluator'] = {'environment_reference_images': {'complete': True, 'images': [None]}}
    value = evidence(attach({'final': state}, storage))
    assert not value['complete'] and value['images'] == []
    assert value['gaps'][0]['reason'] == 'malformed_collector_image_record'
