"""Offline checks for the host setup SDK installer; never touch real SDKs."""
import hashlib
import importlib.util
import json
from pathlib import Path
import zipfile

import pytest

SPEC = importlib.util.spec_from_file_location(
    'setup_android_sdk', Path(__file__).resolve().parents[1] / 'scripts/setup/install_android_sdk.py'
)
installer = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(installer)


@pytest.fixture
def package(tmp_path, monkeypatch):
    cache = tmp_path / 'cache'
    cache.mkdir()
    archive = cache / 'tools.zip'
    with zipfile.ZipFile(archive, 'w') as z:
        z.writestr('tools/source.properties', 'Pkg.Revision=1.0\n')
        info = zipfile.ZipInfo('tools/bin/tool')
        info.external_attr = 0o100755 << 16
        z.writestr(info, '#!/bin/sh\nexit 0\n')
    row = {'package': 'tools;1.0', 'revision': '1.0',
           'url': 'https://example.invalid/tools.zip', 'size': archive.stat().st_size,
           'sha1': hashlib.sha1(archive.read_bytes()).hexdigest()}
    (tmp_path / 'android-sdk.lock.json').write_text(json.dumps({'packages': [row]}))
    monkeypatch.setattr(installer, '__file__', str(tmp_path / 'installer.py'))
    def no_network(*args, **kwargs):
        pytest.fail('Offline regression attempted network access')
    monkeypatch.setattr(installer.urllib.request, 'urlopen', no_network)
    return tmp_path / 'sdk', cache, archive


def test_install_preserves_executable_and_repeat_preserves_data(package):
    sdk, cache, _ = package
    installer.install(sdk, cache)
    tool = sdk / 'tools/1.0/bin/tool'
    assert tool.stat().st_mode & 0o111
    marker = sdk / 'tools/1.0/user-marker'
    marker.write_text('keep')
    installer.install(sdk, cache)
    assert marker.read_text() == 'keep'


def test_corrupt_download_does_not_install(package):
    sdk, cache, archive = package
    archive.write_bytes(b'corrupt')
    with pytest.raises(SystemExit, match='checksum/size mismatch'):
        installer.install(sdk, cache)
    assert not (sdk / 'tools/1.0').exists()


def test_version_conflict_preserves_existing_sdk(package):
    sdk, cache, _ = package
    target = sdk / 'tools/1.0'
    target.mkdir(parents=True)
    props = target / 'source.properties'
    props.write_text('Pkg.Revision=2.0\n')
    with pytest.raises(SystemExit, match='Refusing to overwrite'):
        installer.install(sdk, cache)
    assert props.read_text() == 'Pkg.Revision=2.0\n'
