#!/usr/bin/env python3
"""Check installed Apps' live search with temporary SQLite rows, without model calls.

Build :app:assembleDebugAndroidTest for each search App first. Run on an idle,
leased emulator after installing the matching product APKs. Existing App data
is retained; each instrumentation probe removes its temporary rows in finally.
"""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'src'))
from osnativeworld.benchmark.device_lease import BenchmarkDeviceLease
from osnativeworld.benchmark.installation import expected_apks, inspect_apks

SEARCH_APPS = {'mweibo': 2, 'mqq': 3, 'mdidi': 1, 'mgaode': 2, 'shopping': 2,
               **dict.fromkeys(('fooddelivery', 'hotelbooking', 'calendar', 'sms', 'notes', 'collections', 'ticketbooking'), 1)}


def verify(*, serial: str, output: Path, adb_path: str = 'adb') -> dict:
    """Caller owns the device lease and keeps subjects paused throughout this probe."""
    output.mkdir(parents=True, exist_ok=False, mode=0o700)
    report = {'verified': False, 'serial': serial, 'model_calls': 0, 'checks': []}

    def adb(*parts):
        result = subprocess.run([adb_path, '-s', serial, *parts], capture_output=True, text=True, timeout=90)
        if result.returncode:
            raise RuntimeError(f'ADB {parts[:2]} failed: {result.stderr[:600]}')
        return result.stdout.strip()

    try:
        expected = {package: row for package, row in expected_apks().items() if row['app_id'] in SEARCH_APPS}
        report['installation'] = inspect_apks(expected, serial=serial, adb_path=adb_path)
        if not report['installation']['verified']:
            raise RuntimeError('Install matching current product APKs before testing')
        for app, count in SEARCH_APPS.items():
            package = next(package for package, row in expected.items() if row['app_id'] == app)
            test_package = package + '.test'
            test_apk = ROOT / f'apps/{app}/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk'
            if not test_apk.is_file() and app in {'notes', 'collections'}:
                test_apk = test_apk.with_name(f'{app}-debug-androidTest.apk')
            if not test_apk.is_file():
                raise RuntimeError(f'Build {app} :app:assembleDebugAndroidTest first')
            exists = f'package:{test_package}' in adb('shell', 'pm', 'list', 'packages', test_package).splitlines()
            old_paths = adb('shell', 'pm', 'path', test_package).splitlines() if exists else []
            backup = output / f'{app}-previous-test.apk'
            if old_paths:
                if len(old_paths) != 1 or not re.fullmatch(r'package:/[A-Za-z0-9_./=+~-]+\.apk', old_paths[0]):
                    raise RuntimeError('Cannot preserve existing test APK')
                adb('pull', old_paths[0][8:], str(backup))
            try:
                installed = adb('install', '-r', '-t', str(test_apk))
                if 'Success' not in installed:
                    raise RuntimeError(f'Test APK installation failed: {app}')
                if app == 'mgaode':
                    raw = adb('shell', 'am', 'instrument', '-r', '-w', '-e', 'class',
                              f'{package}.data.SearchVisibilityTest',
                              f'{test_package}/androidx.test.runner.AndroidJUnitRunner')
                    passed = 'OK (1 test)' in raw and 'INSTRUMENTATION_CODE: -1' in raw
                else:
                    runner = (f'{package}.domain.SearchVisibilityInstrumentation' if app == 'shopping'
                              else f'{package}.data.SearchVisibilityInstrumentation' if app in {'mqq', 'mweibo', 'mdidi'}
                              else 'com.dynamicworld.search.KeywordSearchInstrumentation')
                    raw = adb('shell', 'am', 'instrument', '-r', '-w',
                              f'{test_package}/{runner}')
                    passed = ('search_visibility=passed' in raw and
                              f'entity_types_checked={count}' in raw and 'INSTRUMENTATION_CODE: -1' in raw)
                (output / f'{app}.log').write_text(raw + '\n')
                report['checks'].append({'app': app, 'entity_types': count, 'verified': passed,
                                         'test_apk_sha256': hashlib.sha256(test_apk.read_bytes()).hexdigest()})
                if not passed:
                    raise RuntimeError(f'{app} dynamic search failed; see {output / (app + ".log")}')
            finally:
                if backup.exists():
                    adb('install', '-r', '-t', str(backup))
                else:
                    adb('uninstall', test_package)
        report['verified'] = True
    except Exception as error:
        report['error'] = f'{type(error).__name__}: {error}'
    finally:
        (output / 'report.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--adb', default='adb')
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    with BenchmarkDeviceLease.acquire(serial=args.serial, run_id=args.output.name, runner='dynamic-search-preflight'):
        report = verify(serial=args.serial, output=args.output, adb_path=args.adb)
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0 if report['verified'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
