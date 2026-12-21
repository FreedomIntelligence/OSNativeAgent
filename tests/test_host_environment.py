"""The public entrypoint must use the selected SDK despite older system tools."""
import os
from pathlib import Path
import shlex
import shutil
import subprocess


def test_entrypoint_prefers_configured_sdk_and_jdk_over_inherited_path(tmp_path):
    root = Path(__file__).resolve().parents[1]
    shutil.copyfile(root / 'osnative', tmp_path / 'osnative')
    setup = tmp_path / 'setup'
    sdk = tmp_path / 'selected sdk'
    java = tmp_path / 'jdk'
    for folder, names in [(sdk / 'platform-tools', ['adb']), (sdk / 'emulator', ['emulator']),
                          (sdk / 'cmdline-tools/12.0/bin', ['avdmanager']),
                          (sdk / 'cmdline-tools/23.0/bin', ['avdmanager']),
                          (java / 'bin', ['java']), (tmp_path / 'old-tools', ['adb', 'emulator', 'java'])]:
        folder.mkdir(parents=True)
        for name in names:
            (folder / name).write_text('#!/bin/sh\nexit 0\n')
            (folder / name).chmod(0o700)
    setup.mkdir()
    (setup / 'env.sh').write_text('export ANDROID_SDK_ROOT=' + shlex.quote(str(sdk)) + '\n'
        + 'export JAVA_HOME=' + shlex.quote(str(java)) + '\n'
        + 'export PATH=' + shlex.quote(str(tmp_path / 'old-tools')) + ':"$PATH"\n')
    interpreter = tmp_path / '.venv/bin/python'
    interpreter.parent.mkdir(parents=True)
    interpreter.write_text('#!/bin/bash\ncommand -v adb\ncommand -v emulator\ncommand -v java\ncommand -v avdmanager\n')
    interpreter.chmod(0o700)
    result = subprocess.run(['bash', str(tmp_path / 'osnative'), 'experiment', '--dry-run'],
        env={**os.environ, 'OSNATIVE_SETUP_DIR': str(setup)}, text=True, capture_output=True, check=True)
    assert result.stdout.splitlines() == [str(sdk / 'platform-tools/adb'),
        str(sdk / 'emulator/emulator'), str(java / 'bin/java'), str(sdk / 'cmdline-tools/23.0/bin/avdmanager')]
