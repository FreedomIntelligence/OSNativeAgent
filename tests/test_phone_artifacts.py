import json
from pathlib import Path
import re
import subprocess
from zipfile import ZipFile

import pytest

import osnative_apps as phone
from osnativeworld.benchmark.execution_policy import validation_policy

ROOT = Path(__file__).resolve().parents[1]


@pytest.mark.parametrize('apk', sorted((ROOT / 'apks').glob('*.apk')), ids=lambda path: path.name)
def test_bundled_apks_do_not_embed_build_user_paths(apk):
    # Scan decompressed entries: personal paths in DEX are hidden by ZIP compression.
    user_path = re.compile(
        rb'/(?:home|Users)/[^/\x00\r\n]+/'
        rb'|[A-Za-z]:[\\/]Users[\\/][^\\/\x00\r\n]+[\\/]'
    )
    with ZipFile(apk) as archive:
        for entry in archive.infolist():
            if not entry.is_dir():
                embedded_path = user_path.search(archive.read(entry))
                assert embedded_path is None, (
                    f'Build user path embedded in {apk.name}:{entry.filename}'
                )


def test_all_non_system_packages_have_buildable_source():
    manifest = json.loads((ROOT / 'apks/manifest.json').read_text())
    local = [r for r in manifest.values() if r['source'] == 'workspace_apk']
    assert len(local) == 17
    additional = phone.bundled_apps(check_apks=False)
    assert sum(r['source'] == 'system_image' for r in manifest.values()) == 2
    for row in local + additional:
        module = row.get('app_id', row.get('id'))
        project = 'osagent' if module in {'alarm', 'notes', 'collections'} else module
        assert (ROOT / 'apps' / project / 'gradlew').is_file()
        assert (ROOT / 'apps' / module / 'app/build.gradle.kts').is_file()


def test_source_checkout_builds_without_prebuilt_apks_and_reuses_outputs(tmp_path, monkeypatch):
    catalog = Path('src/osnativeworld/benchmark/catalog/mobile_world_catalog.json')
    (tmp_path / catalog).parent.mkdir(parents=True)
    (tmp_path / catalog).write_bytes((ROOT / catalog).read_bytes())
    (tmp_path / 'apks').mkdir()
    (tmp_path / 'apks/additional-apps.json').write_bytes((ROOT / 'apks/additional-apps.json').read_bytes())
    packages = {app['id']: app['package'] for app in json.loads((ROOT / catalog).read_text())['apps']}
    packages['osagent'] = 'org.osnative.agent'
    calls = []
    def build(ids, *, root):
        calls.append(ids)
        for app in ids:
            target = phone._workspace_apk(root, app)
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(packages[app])
            target.with_name('output-metadata.json').write_text(json.dumps({
                'version': 3, 'artifactType': {'type': 'APK'},
                'applicationId': packages[app], 'elements': [{'outputFile': target.name}]}))
    monkeypatch.setattr(phone, 'build_phone', build)
    monkeypatch.setattr(phone, 'apk_identity', lambda path: Path(path).read_text())
    with validation_policy('standard'):
        assert phone.prepare_phone(tmp_path) == 18
        assert len(calls) == 1 and len(calls[0]) == 18
        assert 'email' in calls[0] and 'osagent' in calls[0]
        assert not list((tmp_path / 'apks').glob('*.apk'))
        assert phone.prepare_phone(tmp_path) == 18
        assert len(calls) == 1
        email = phone._workspace_apk(tmp_path, 'email')
        before = email.read_bytes()
        assert phone.prepare_bundled_apps(tmp_path) == 0
        assert email.read_bytes() == before
        assert phone.bundled_apps(tmp_path)[0]['apk'] == str(email)
        phone._workspace_apk(tmp_path, 'notes').unlink()
        assert phone.prepare_phone(tmp_path) == 18
        assert calls[1] == ['notes']


def test_preparation_never_invokes_gradle_or_adb(tmp_path, monkeypatch):
    catalog = Path('src/osnativeworld/benchmark/catalog/mobile_world_catalog.json')
    (tmp_path / catalog).parent.mkdir(parents=True)
    (tmp_path / catalog).write_bytes((ROOT / catalog).read_bytes())
    (tmp_path / 'apks').mkdir()
    manifest = json.loads((ROOT / 'apks/manifest.json').read_text())
    for package, row in manifest.items():
        if row.get('delivery') == 'prebuilt':
            (tmp_path / row['artifact']).write_text(package)
    (tmp_path / 'apks/manifest.json').write_text(json.dumps(manifest))
    monkeypatch.setattr(phone, 'apk_identity', lambda path: Path(path).read_text())
    def unexpected_process(*args, **kwargs):
        pytest.fail('Artifact staging must not invoke Gradle or ADB')
    monkeypatch.setattr(subprocess, 'run', unexpected_process)
    with validation_policy('standard'):
        assert phone.prepare_prebuilt_phone(tmp_path) == 17
    outputs = list((tmp_path / 'apps').glob('*/app/build/outputs/apk/debug/*.apk'))
    assert len(outputs) == 17
    for package, row in manifest.items():
        if row.get('delivery') == 'prebuilt':
            assert any(apk.read_text() == package for apk in outputs)


@pytest.fixture
def staged_phone(tmp_path, monkeypatch):
    catalog = Path('src/osnativeworld/benchmark/catalog/mobile_world_catalog.json')
    (tmp_path / catalog).parent.mkdir(parents=True)
    (tmp_path / catalog).write_bytes((ROOT / catalog).read_bytes())
    (tmp_path / 'apks').mkdir()
    manifest = json.loads((ROOT / 'apks/manifest.json').read_text())
    for package, row in manifest.items():
        if row.get('delivery') == 'prebuilt':
            (tmp_path / row['artifact']).write_text(package)
    (tmp_path / 'apks/manifest.json').write_text(json.dumps(manifest))
    monkeypatch.setattr(phone, 'apk_identity', lambda path: Path(path).read_text().split('|')[0])
    with validation_policy('standard'):
        phone.prepare_prebuilt_phone(tmp_path)
    return tmp_path


def test_startup_preserves_an_explicit_gradle_agent_build(staged_phone):
    target = staged_phone / 'apps/osagent/app/build/outputs/apk/debug/app-debug.apk'
    target.write_text('org.osnative.agent|new-debug-question-bridge')
    metadata = {'version': 3, 'artifactType': {'type': 'APK', 'kind': 'Directory'},
                'applicationId': 'org.osnative.agent', 'elements': [{'outputFile': target.name}]}
    target.with_name('output-metadata.json').write_text(json.dumps(metadata))
    before = target.stat().st_mtime_ns
    with validation_policy('standard'):
        assert phone.prepare_prebuilt_phone(staged_phone) == 16
        assert phone.prepare_prebuilt_phone(staged_phone) == 16
    assert target.read_text().endswith('|new-debug-question-bridge')
    assert target.stat().st_mtime_ns == before
    assert json.loads(target.with_name('output-metadata.json').read_text()) == metadata


def test_incompatible_workspace_build_fails_before_staging(staged_phone):
    target = staged_phone / 'apps/osagent/app/build/outputs/apk/debug/app-debug.apk'
    target.write_text('other.package')
    target.with_name('output-metadata.json').write_text(json.dumps({
        'version': 3, 'artifactType': {'type': 'APK'}, 'applicationId': 'org.osnative.agent',
        'elements': [{'outputFile': target.name}]}))
    before = {path: path.read_bytes() for path in (staged_phone / 'apps').glob('*/app/build/outputs/apk/debug/*')}
    with validation_policy('standard'), pytest.raises(ValueError, match='build identity'):
        phone.prepare_prebuilt_phone(staged_phone)
    assert all(path.read_bytes() == data for path, data in before.items())


def test_single_app_build_uses_existing_gradle_entry(monkeypatch):
    calls = []
    monkeypatch.setattr(phone, 'bundled_apps', lambda **kwargs: [])
    monkeypatch.setattr(subprocess, 'run', lambda args, **kwargs: calls.append((args, kwargs['cwd'])))
    phone.build_phone(['osagent'])
    assert calls == [(['./gradlew', ':app:assembleDebug', '--no-daemon', '--console=plain'], ROOT / 'apps/osagent')]
    with pytest.raises(ValueError, match='Unknown build App'):
        phone.build_phone(['missing'])
    assert len(calls) == 1
