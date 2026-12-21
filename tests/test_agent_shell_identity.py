"""Provisioning restores the selected device's AppFunction caller identity."""
import json
import os
from pathlib import Path
import subprocess
import sys

import pytest

ROOT = Path(__file__).resolve().parents[1]


@pytest.mark.parametrize('initial_uid,unroot_uid,unroot_exit,expected_success', [
    ('0', '2000', 0, True),
    ('2000', '2000', 0, True),
    ('0', '0', 0, False),
    ('0', '2000', 1, False),
    ('10001', '2000', 0, False),
])
def test_shell_identity_preparation_uses_selected_device_and_rejects_bad_uid(
        tmp_path, initial_uid, unroot_uid, unroot_exit, expected_success):
    uid_file = tmp_path / 'uid'
    uid_file.write_text(initial_uid)
    calls = tmp_path / 'calls.jsonl'
    adb = tmp_path / 'adb'
    adb.write_text('#!' + sys.executable + '\n' + '''import json, os, pathlib, sys
assert sys.argv[1:3] == ['-s', 'emulator-fixture']
args = sys.argv[3:]
with open(os.environ['IDENTITY_TEST_CALLS'], 'a') as log:
    log.write(json.dumps(args) + '\\n')
uid = pathlib.Path(os.environ['IDENTITY_TEST_UID'])
if args == ['shell', 'id', '-u']:
    print(uid.read_text() + '\\r')
elif args == ['unroot']:
    if int(os.environ['IDENTITY_TEST_UNROOT_EXIT']):
        raise SystemExit(int(os.environ['IDENTITY_TEST_UNROOT_EXIT']))
    uid.write_text(os.environ['IDENTITY_TEST_UNROOT_UID'])
elif args != ['wait-for-device']:
    raise SystemExit('unexpected command')
''')
    adb.chmod(0o700)
    source = (ROOT / 'scripts/initialize_agent.sh').read_text()
    function = source[source.index('ensure_adb_shell_uid() {'):source.index('append_secure_component() {')]
    harness = '''set -Eeuo pipefail
SERIAL=emulator-fixture
ADB=("$1" -s "$SERIAL")
die() { echo "$*" >&2; exit 1; }
'''
    result = subprocess.run(['bash', '-c', harness + function + '\nensure_adb_shell_uid',
                             'identity-test', str(adb)], text=True, capture_output=True, env={
        **os.environ, 'IDENTITY_TEST_CALLS': str(calls), 'IDENTITY_TEST_UID': str(uid_file),
        'IDENTITY_TEST_UNROOT_UID': unroot_uid, 'IDENTITY_TEST_UNROOT_EXIT': str(unroot_exit),
    })
    assert (result.returncode == 0) == expected_success
    commands = [json.loads(line) for line in calls.read_text().splitlines()]
    assert commands[0] == ['shell', 'id', '-u']
    if initial_uid == '0':
        assert commands[1] == ['unroot']
        if unroot_exit == 0:
            assert commands[2:] == [['wait-for-device'], ['shell', 'id', '-u']]
    else:
        assert commands == [['shell', 'id', '-u']]
    assert not any(command in (['root'], ['shell', 'am', 'start']) for command in commands)


def test_uid_restoration_is_after_provisioning_and_before_runtime_work():
    source = (ROOT / 'scripts/initialize_agent.sh').read_text()
    start = source.index('\nselect_target_agent\n')
    provisioning = source.index('\nconfigure_os_registration\n', start)
    restoration = source.index('\nensure_adb_shell_uid\n', provisioning)
    assert provisioning < restoration < source.index('agent_api_up() {')


@pytest.mark.parametrize('ready,uid,expected_success', [
    (True, '2000', True),
    (True, '0', False),
    (False, '2000', False),
    (None, None, False),
    ('true', '2000', False),
    (True, 2000, False),
])
def test_host_readiness_requires_verified_shell_transport(ready, uid, expected_success):
    source = (ROOT / 'scripts/initialize_agent.sh').read_text()
    function = source[source.index('verify_appfunctions_ready() {'):source.index('append_secure_component() {')]
    identity = {'device_id': 'fixture-device', 'state_instance_id': 'fixture-state'}
    provider = 'Result: Bundle[{result_json=' + json.dumps({'ok': True, 'device_identity': identity}) + '}]'
    status = {'appfunctions_bridge': {'enabled': True, 'serial': 'emulator-fixture',
                                      'transport_ready': ready, 'transport_uid': uid},
              'device_identity': identity}
    result = subprocess.run(['bash', '-c', function + '\nverify_appfunctions_ready "$1" "$2"',
                             'readiness-test', 'emulator-fixture', provider], input=json.dumps(status),
                            text=True, capture_output=True)
    assert (result.returncode == 0) == expected_success


def test_host_readiness_gate_runs_before_agent_activation():
    source = (ROOT / 'scripts/initialize_agent.sh').read_text()
    gate = source.index('\nverify_appfunctions_ready "$SERIAL" "$ADB_IDENTITY"')
    assert gate < source.index('CLEAR_RESULT="$(agent_control clear)"')
    assert gate < source.index('ENABLE_RESULT="$(agent_control enable)"')


@pytest.mark.parametrize('model,valid', [
    ('provider/model:free', True), ('glm-fixture', True), ('', True),
    ('model;command', False), ('two words', False), ('model\nother', False),
])
def test_model_override_validation_matches_runtime_identifier_format(model, valid):
    source = (ROOT / 'scripts/initialize_agent.sh').read_text()
    validation = source[source.index('if [[ -n "$MODEL_OVERRIDE" &&'):source.index('require_command adb')]
    result = subprocess.run(['bash', '-c', 'MODEL_OVERRIDE="$1"\ndie() { exit 1; }\n' + validation,
                             'model-id-test', model], text=True, capture_output=True)
    assert (result.returncode == 0) == valid
