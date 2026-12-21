#!/usr/bin/env python3
"""Read-only host check: can this machine run DynamicWorld, and how many workers?

Runs before or after setup with the system python3 (standard library only).
It boots no device, changes no file and calls no model.
"""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import platform
import shutil
import socket
import subprocess

ROOT = Path(__file__).resolve().parents[1]
SETUP_DIR = Path(os.environ.get('OSNATIVE_SETUP_DIR', Path.home() / '.local/share/osnative'))
# Measured on API 37 / swiftshader (scripts/start_emulator.sh flags), 24 CPUs /
# 26.7 GiB: 5 x 3072 MiB and 6 x 2048 MiB phones RESET in parallel without
# errors; 7 x 2048 MiB swapped and Android became unresponsive. Host RSS of one
# headless emulator is guest RAM plus about 1.0 GiB; parallel RESET peaks at
# about 2.7 busy host cores per phone. See docs/guide/server.md.
EMULATOR_OVERHEAD_MB = 1200
BUSY_CORES_PER_PHONE = 3.0
HOST_RESERVE_MB = 5120      # per-worker Python runners, Node, ADB server, page cache
DISK_PER_PHONE_GB = 8       # AVD overlay and userdata actually written
DISK_BASE_GB = 25           # SDK, system image, Gradle cache, APK builds
SCENARIOS = 16              # whole scenarios are the unit of parallel work


def meminfo():
    values = {}
    for line in Path('/proc/meminfo').read_text().splitlines():
        key, _, rest = line.partition(':')
        values[key] = int(rest.split()[0]) // 1024
    return values


def os_release():
    try:
        rows = dict(line.split('=', 1) for line in Path('/etc/os-release').read_text().splitlines() if '=' in line)
        return rows.get('PRETTY_NAME', '').strip('"')
    except OSError:
        return 'unknown'


def is_wsl():
    return 'microsoft' in platform.release().lower()


def port_free(port):
    with socket.socket() as sock:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            sock.bind(('127.0.0.1', port))
        except OSError:
            return False
    return True


def sdk_root():
    for value in (os.environ.get('ANDROID_SDK_ROOT'), os.environ.get('ANDROID_HOME'),
                  os.environ.get('OSNATIVE_ANDROID_SDK'), SETUP_DIR / 'android-sdk', Path.home() / 'Android/Sdk'):
        if value and Path(value, 'platform-tools').is_dir():
            return Path(value)
    return None


def adb_version(path):
    try:
        out = subprocess.run([str(path), 'version'], capture_output=True, text=True, timeout=10).stdout
    except (OSError, subprocess.TimeoutExpired):
        return None
    return next((line.split(' ', 1)[1] for line in out.splitlines() if line.startswith('Version ')), None)


def check(phone_memory_mb, workers):
    results = []

    def add(level, name, detail, fix=None):
        results.append({'level': level, 'check': name, 'detail': detail, **({'fix': fix} if fix else {})})

    # Hard requirements: the pinned SDK is linux-x86_64 and the x86_64 image needs KVM.
    machine = platform.machine()
    if platform.system() == 'Linux' and machine == 'x86_64':
        add('ok', 'platform', f'Linux x86_64 · {os_release()}' + (' · WSL2' if is_wsl() else ''))
    else:
        add('fail', 'platform', f'{platform.system()} {machine}',
            'Use Linux x86_64 (any distribution; Ubuntu/Debian get automatic packages).')
    kvm = Path('/dev/kvm')
    if kvm.exists() and os.access(kvm, os.R_OK | os.W_OK):
        add('ok', 'kvm', '/dev/kvm is usable')
    elif kvm.exists():
        add('fail', 'kvm', '/dev/kvm exists but this user cannot open it',
            'sudo usermod -aG kvm "$USER", then log in again.')
    else:
        add('fail', 'kvm', '/dev/kvm is missing',
            'Bare metal: enable VT-x/AMD-V in BIOS and load kvm_intel/kvm_amd. Cloud VM: choose an instance '
            'type with nested virtualization enabled (or a bare-metal type). WSL2: enable nestedVirtualization.')

    cpus = os.cpu_count() or 1
    mem = meminfo()
    total_mb, avail_mb = mem['MemTotal'], mem['MemAvailable']
    free_gb = shutil.disk_usage(ROOT).free // 1024 ** 3
    avd_home = Path(os.environ.get('ANDROID_AVD_HOME', Path.home() / '.android/avd'))
    avd_free_gb = shutil.disk_usage(avd_home if avd_home.exists() else Path.home()).free // 1024 ** 3
    per_phone_mb = phone_memory_mb + EMULATOR_OVERHEAD_MB
    by_memory = max(0, (total_mb - HOST_RESERVE_MB) // per_phone_mb)
    by_cpu = max(1, int(cpus // BUSY_CORES_PER_PHONE))
    by_disk = max(0, (min(free_gb, avd_free_gb) - DISK_BASE_GB) // DISK_PER_PHONE_GB)
    recommended = int(min(by_memory, by_cpu, by_disk, SCENARIOS))
    limit = {'memory': by_memory, 'cpu': by_cpu, 'disk': by_disk}
    binding = min(limit, key=limit.get)
    add('ok' if recommended >= 1 else 'fail', 'capacity',
        f'{cpus} CPUs, {total_mb // 1024} GiB RAM ({avail_mb // 1024} GiB available), {free_gb} GiB free disk; '
        f'phone RAM {phone_memory_mb} MiB -> up to {recommended} parallel workers (limited by {binding})',
        None if recommended >= 1 else 'One phone needs about 4 cores, '
        f'{(per_phone_mb + HOST_RESERVE_MB) // 1024 + 1} GiB RAM and {DISK_BASE_GB + DISK_PER_PHONE_GB} GiB disk.')
    if workers:
        level = 'ok' if workers <= recommended else 'warn'
        add(level, 'requested workers', f'--workers {workers}: ' + (
            'fits' if level == 'ok' else f'exceeds the estimate of {recommended}'),
            None if level == 'ok' else 'Lower --workers, or reduce OSNATIVE_PHONE_MEMORY_MB (minimum 2048 tested).')

    # Tooling that silently breaks multi-device runs.
    sdk = sdk_root()
    if sdk is None:
        add('warn', 'android sdk', 'not installed yet', 'bash osnative setup')
    else:
        pinned = adb_version(sdk / 'platform-tools/adb')
        others = {str(p): adb_version(p) for p in {Path(p).resolve() for p in
                  [shutil.which('adb', path=d) for d in os.environ.get('PATH', '').split(os.pathsep)] if p}
                  if p != (sdk / 'platform-tools/adb').resolve()}
        stray = {path: version for path, version in others.items() if version and version != pinned}
        if stray:
            add('warn', 'adb', f'SDK adb {pinned}; other adb on PATH: ' + ', '.join(f'{p} ({v})' for p, v in stray.items()),
                'Use only the SDK adb: run commands through `bash osnative`, or remove the distribution package '
                '(sudo apt remove adb). Two adb builds sharing port 5037 can restart the server and drop every device.')
        else:
            add('ok', 'adb', f'SDK adb {pinned}')
        env_sh = SETUP_DIR / 'env.sh'
        if env_sh.is_file():
            text = env_sh.read_text()
            line = next((row for row in text.splitlines() if row.startswith('export PATH=')), '')
            if '/usr/bin' in line.split('platform-tools')[0]:
                add('warn', 'env.sh', f'{env_sh} puts /usr/bin before the SDK tools',
                    'Rerun bash osnative setup to regenerate it.')
    if is_wsl():
        add('warn', 'wsl', 'WSL2 works but shares RAM with Windows; .wslconfig memory= caps the phones',
            'Set memory= in %UserProfile%\\.wslconfig to leave Windows at least 4 GiB.')

    count = max(workers or recommended or 1, 1)
    busy = [port for i in range(count) for port in (5554 + 2 * i, 5555 + 2 * i, 37537 + 100 * i, 37538 + 100 * i)
            if not port_free(port)]
    if busy and shutil.which('pgrep') and subprocess.run(['pgrep', '-f', 'qemu-system'], capture_output=True).returncode == 0:
        add('ok', 'ports', f'{len(busy)} worker ports in use by running emulators/runtimes')
    elif busy:
        add('warn', 'ports', 'in use: ' + ', '.join(map(str, busy[:8])), 'Stop the owning process or choose other workers.')
    else:
        add('ok', 'ports', f'emulator and runtime ports free for {count} workers')

    env = ROOT / '.env'
    if env.is_file():
        keys = {line.split('=', 1)[0] for line in env.read_text().splitlines()
                if '=' in line and not line.lstrip().startswith('#') and line.split('=', 1)[1].strip()}
        missing = [key for key in ('OPENAI_API_KEY', 'OPENAI_BASE_URL', 'OPENAI_MODEL') if key not in keys]
        mode = env.stat().st_mode & 0o777
        if missing:
            add('warn', '.env', 'missing ' + ', '.join(missing), 'Fill them in before start/experiment.')
        elif mode & 0o077:
            add('warn', '.env', f'permissions {oct(mode)}', 'chmod 600 .env')
        else:
            add('ok', '.env', 'model settings present (values not shown)')
    else:
        add('warn', '.env', 'not created yet', 'bash osnative setup creates it from .env.example')
    return results, recommended


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--workers', type=int, help='Check whether this many parallel workers fit')
    parser.add_argument('--phone-memory-mb', type=int,
                        default=int(os.environ.get('OSNATIVE_PHONE_MEMORY_MB', 3072)),
                        help='Guest RAM per phone (default: $OSNATIVE_PHONE_MEMORY_MB or 3072)')
    parser.add_argument('--json', action='store_true')
    args = parser.parse_args(argv)
    results, recommended = check(args.phone_memory_mb, args.workers)
    if args.json:
        print(json.dumps({'checks': results, 'recommended_workers': recommended}, indent=2, ensure_ascii=False))
    else:
        marks = {'ok': 'OK  ', 'warn': 'WARN', 'fail': 'FAIL'}
        for row in results:
            print(f"[{marks[row['level']]}] {row['check']}: {row['detail']}")
            if row.get('fix'):
                print(f"       -> {row['fix']}")
        print(f'\nRecommended: bash osnative experiment --workers {max(recommended, 1)} --output results/...')
    return 1 if any(row['level'] == 'fail' for row in results) else 0


if __name__ == '__main__':
    raise SystemExit(main())
