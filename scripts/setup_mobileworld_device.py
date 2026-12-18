#!/usr/bin/env python3
"""Install the independent ADB Keyboard required by MobileWorld's real-device guide."""
from __future__ import annotations
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import urllib.request

from osnativeworld.benchmark.device_lease import BenchmarkDeviceLease

APK_URL = 'https://github.com/senzhk/ADBKeyBoard/releases/download/v2.5-dev/keyboardservice-debug.apk'
APK_SHA256 = '41a8a0996d7397a2390d1ca16a75cb66c4a7bdaa89cf4e63600a4d3fb346fbbb'


def provision(*, serial: str, adb: str, cache: Path) -> dict:
    cache.mkdir(parents=True, exist_ok=True)
    apk = cache / 'adbkeyboard-v2.5-dev.apk'
    if not apk.exists():
        with urllib.request.urlopen(APK_URL, timeout=30) as response:
            data = response.read()
        if hashlib.sha256(data).hexdigest() != APK_SHA256:
            raise RuntimeError('ADB Keyboard release SHA-256 mismatch')
        apk.write_bytes(data)
    if hashlib.sha256(apk.read_bytes()).hexdigest() != APK_SHA256:
        raise RuntimeError('cached ADB Keyboard SHA-256 mismatch')
    def run(*args):
        result = subprocess.run([adb, '-s', serial, *args], capture_output=True, text=True, timeout=60)
        if result.returncode:
            raise RuntimeError((result.stderr or result.stdout)[-500:])
        return result.stdout.strip()
    before = run('shell', 'settings', 'get', 'secure', 'default_input_method')
    installed = 'package:com.android.adbkeyboard' in run('shell', 'pm', 'list', 'packages', 'com.android.adbkeyboard').splitlines()
    paths = run('shell', 'pm', 'path', 'com.android.adbkeyboard') if installed else ''
    installed_hash = None
    if paths.startswith('package:') and len(paths.splitlines()) == 1:
        installed_hash = run('shell', 'sha256sum', paths[8:]).split()[0]
    changed = installed_hash != APK_SHA256
    if changed:
        run('install', '-r', str(apk.resolve()))
    paths = run('shell', 'pm', 'path', 'com.android.adbkeyboard')
    if not paths.startswith('package:') or len(paths.splitlines()) != 1:
        raise RuntimeError('ADB Keyboard installation not found')
    if run('shell', 'sha256sum', paths[8:]).split()[0] != APK_SHA256:
        raise RuntimeError('installed ADB Keyboard SHA-256 mismatch')
    after = run('shell', 'settings', 'get', 'secure', 'default_input_method')
    if after != before:
        raise RuntimeError('setup unexpectedly changed the default keyboard')
    return {'package': 'com.android.adbkeyboard', 'release': 'v2.5-dev', 'url': APK_URL,
            'sha256': APK_SHA256, 'installed': changed, 'default_ime': after}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--adb', default='adb')
    parser.add_argument('--cache', type=Path, default=Path('.agent/deps/mobileworld'))
    args = parser.parse_args()
    with BenchmarkDeviceLease.acquire(serial=args.serial, run_id='mobileworld-device-setup', runner='mobileworld-setup'):
        print(json.dumps(provision(serial=args.serial, adb=args.adb, cache=args.cache), indent=2))


if __name__ == '__main__':
    main()
