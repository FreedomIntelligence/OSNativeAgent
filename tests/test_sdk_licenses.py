"""Accepted SDK licenses must not trigger sdkmanager's remote catalogue fetch."""
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import subprocess

import pytest

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location('sdk_licenses', ROOT / 'scripts/setup/check_sdk_licenses.py')
licenses = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(licenses)


def test_local_records_distinguish_current_and_old_acceptance(tmp_path):
    sdk = tmp_path / 'sdk'
    folder = sdk / 'licenses'
    folder.mkdir(parents=True)
    digest = hashlib.sha1(b'current terms').hexdigest()
    lock = tmp_path / 'lock.json'
    lock.write_text(json.dumps({'packages': [{'package': 'platform-tools', 'licenses': ['sdk-license']}],
                               'licenses': {'sdk-license': {'sha1': digest}}}))
    assert licenses.missing_licenses(sdk, lock) == ['sdk-license']
    record = folder / 'sdk-license'
    record.write_text(hashlib.sha1(b'old terms').hexdigest() + '\n')
    assert licenses.missing_licenses(sdk, lock) == ['sdk-license']
    record.write_text(record.read_text() + digest + '\n')
    assert licenses.missing_licenses(sdk, lock) == []
    # Installed metadata with additional terms must not be mistaken for the lock's terms.
    metadata = sdk / 'platform-tools/package.xml'
    metadata.parent.mkdir()
    metadata.write_text('<repository><license id="sdk-license">new installed terms</license>'
                        '<localPackage><uses-license ref="sdk-license"/></localPackage></repository>')
    assert licenses.missing_licenses(sdk, lock) == ['sdk-license']


@pytest.mark.parametrize('already_accepted', [True, False])
def test_setup_only_calls_sdkmanager_when_acceptance_is_missing(tmp_path, already_accepted):
    sdk = tmp_path / 'sdk'
    (sdk / 'licenses').mkdir(parents=True)
    lock = json.loads((ROOT / 'scripts/setup/android-sdk.lock.json').read_text())
    digest = lock['licenses']['android-sdk-license']['sha1']
    if already_accepted:
        (sdk / 'licenses/android-sdk-license').write_text(digest + '\n')
    source = (ROOT / 'scripts/setup_osnative_host.sh').read_text()
    start = source.index('if ! python3 "$ROOT/scripts/setup/check_sdk_licenses.py"')
    block = source[start:source.index('\nAVD_NAME=', start)]
    harness = '''
set -e
sdkmanager() {
    printf 'called\\n' >> "$CALL_LOG"
    # Stand-in for the user's acceptance in this isolated fake SDK.
    printf '%s\\n' "$TEST_DIGEST" > "$SDK/licenses/android-sdk-license"
}
die() { echo "$*" >&2; exit 1; }
'''
    env = {**os.environ, 'ROOT': str(ROOT), 'SDK': str(sdk), 'TEST_DIGEST': digest,
           'CALL_LOG': str(tmp_path / 'calls'), 'PYTHONDONTWRITEBYTECODE': '1'}
    result = subprocess.run(['bash', '-c', harness + block], env=env, text=True, capture_output=True, check=True)
    assert 'skipping sdkmanager --licenses' in result.stdout
    assert (tmp_path / 'calls').exists() == (not already_accepted)
