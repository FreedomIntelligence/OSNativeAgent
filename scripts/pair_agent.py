"""Pair the selected local emulator through the existing shell-only debug API."""
import argparse
import base64
import json
from pathlib import Path
import re
import subprocess
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'src'))
from osnativeworld.runtime_endpoints import runtime_ports


def pair(serial, launcher_log):
    if not re.fullmatch(r'emulator-[0-9]+', serial):
        raise ValueError('Automatic pairing requires a local emulator')
    codes = re.findall(r'^Android pairing code: ([0-9]{8})$', Path(launcher_log).read_text(), re.M)
    if not codes:
        raise ValueError('No current pairing code available; restart the managed runtime')
    # Supply the command on stdin, not the host process command line. Never
    # forward provider output or subprocess exceptions containing credentials.
    endpoint = base64.b64encode(f'127.0.0.1:{runtime_ports()[0]}'.encode()).decode()
    command = ('content call --uri content://org.osnative.agent.research.provider '
               '--method benchmark_pair --extra endpoint_b64:s:' + endpoint
               + ' --extra code:s:' + codes[-1] + '\n')
    result = subprocess.run(['adb', '-s', serial, 'shell', 'sh'], input=command,
                            text=True, capture_output=True, timeout=45)
    raw = result.stdout.strip().removeprefix('Result: ').strip()
    prefix, suffix = 'Bundle[{result_json=', '}]'
    if result.returncode or not raw.startswith(prefix) or not raw.endswith(suffix):
        raise ValueError('Automatic pairing unavailable: check the installed research APK and ADB connection')
    try:
        value = json.loads(raw[len(prefix):-len(suffix)])
    except ValueError:
        raise ValueError('Automatic pairing returned an unreadable response') from None
    if value.get('ok') is not True:
        raise ValueError('Automatic pairing rejected; the runtime code may already be used')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--launcher-log', required=True, type=Path)
    args = parser.parse_args()
    try:
        pair(args.serial, args.launcher_log)
    except (OSError, ValueError, subprocess.SubprocessError) as exc:
        # Do not echo subprocess output or a timeout's input/command.
        print(str(exc) if isinstance(exc, ValueError) else 'Automatic pairing failed: ADB transport or local runtime log unavailable')
        return 1
    print('Automatic pairing accepted; waiting for the authenticated Android link')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
