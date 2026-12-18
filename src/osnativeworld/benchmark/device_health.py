"""Framework-only admission evidence, never a subject observation or repair.

Callers hold the device lease. Rejection does not dismiss dialogs, restart
services, change Android ANR timeouts, or make model requests.
"""
from __future__ import annotations

import hashlib
import re
import subprocess
import time
from typing import Callable

CORE_PROCESSES = ('system_server', 'surfaceflinger', 'com.android.systemui')
CORE_FAILURE = re.compile(r'(?:system_server|com\.android\.(?:systemui|phone))(?:[,/\s:]|$)')


class AndroidHealthError(RuntimeError):
    def __init__(self, report: dict):
        self.report = report
        super().__init__('Android environment unhealthy: ' + ','.join(report['errors']))


def analyze_snapshot(raw: dict[str, str]) -> list[str]:
    """Accept only a booted framework with no current-boot core ANR/crash."""
    errors = []
    if raw['state'].strip() != 'device':
        errors.append('ANDROID_OFFLINE')
    if raw['boot_completed'].strip() != '1':
        errors.append('ANDROID_BOOT_INCOMPLETE')
    if not re.fullmatch(r'[0-9a-f-]{36}', raw['boot_id'].strip()):
        errors.append('ANDROID_BOOT_ID_UNREADABLE')
    for process in CORE_PROCESSES:
        if not re.fullmatch(r'\d+', raw['pid:' + process].strip()):
            errors.append('ANDROID_CORE_PROCESS_MISSING:' + process)
    if re.search(r'\bmNotResponding=true\b|\bmCrashing=true\b', raw['processes']):
        errors.append('ANDROID_PROCESS_UNRESPONSIVE')
    if re.search(r'Application (?:Not Responding|Error):', raw['window']):
        errors.append('ANDROID_ERROR_DIALOG')
    if any(CORE_FAILURE.search(line) for line in raw['events'].splitlines()
           if re.search(r'\bam_(?:anr|crash)\b', line)):
        errors.append('ANDROID_CORE_ANR_OR_CRASH_THIS_BOOT')
    # API 37 has both activity and task snapshot controllers: check the task one.
    if raw['api'].strip() == '37':
        match = re.search(r'mSnapshotEnabled=(true|false)\s+SnapshotCache Task', raw['window'])
        if not match or match.group(1) != 'false':
            errors.append('ANDROID_TASK_SNAPSHOTS_UNSAFE')
    return errors


def inspect_android_health(*, serial: str, adb_path: str = 'adb',
                           stability_window_s: float = 0,
                           invoke: Callable | None = None,
                           settle: Callable = time.sleep) -> dict:
    if not re.fullmatch(r'[A-Za-z0-9._:-]+', serial):
        raise ValueError('invalid Android serial')
    if not 0 <= stability_window_s <= 60:
        raise ValueError('stability window must be between 0 and 60 seconds')
    report = {'protocol': 'osnativeworld.android_health.v1', 'serial': serial,
              'verified': False, 'errors': [], 'model_calls': 0,
              'stability_window_s': stability_window_s,
              'scope': 'Fresh framework health and current-boot core failures; not task evidence.'}
    raw = {}

    def adb(*args):
        if invoke is not None:
            return invoke(tuple(args))
        result = subprocess.run([adb_path, '-s', serial, *args], capture_output=True,
                                text=True, timeout=30)
        if result.returncode:
            raise RuntimeError('ADB read failed')
        return result.stdout.strip()

    def snapshot():
        values = {'state': adb('get-state'),
                  'boot_completed': adb('shell', 'getprop', 'sys.boot_completed'),
                  'boot_id': adb('shell', 'cat', '/proc/sys/kernel/random/boot_id'),
                  'api': adb('shell', 'getprop', 'ro.build.version.sdk')}
        for process in CORE_PROCESSES:
            values['pid:' + process] = adb('shell', 'pidof', process)
        values['processes'] = adb('shell', 'dumpsys', 'activity', 'processes')
        values['window'] = adb('shell', 'dumpsys', 'window')
        values['events'] = adb('logcat', '-d', '-b', 'events', '-v', 'brief', '-s', 'am_anr:I', 'am_crash:I')
        if not values['processes'].strip() or not values['window'].strip():
            raise RuntimeError('Empty framework diagnostics')
        return values

    try:
        raw = snapshot()
        errors = analyze_snapshot(raw)
        before = {key: raw[key].strip() for key in ('boot_id', *('pid:' + p for p in CORE_PROCESSES))}
        if stability_window_s and not errors:
            settle(stability_window_s)
            raw = snapshot()
            errors.extend(analyze_snapshot(raw))
            if any(raw[key].strip() != value for key, value in before.items()):
                errors.append('ANDROID_FRAMEWORK_RESTARTED')
        report.update(boot_id=raw['boot_id'].strip(),
                      pids={p: raw['pid:' + p].strip() for p in CORE_PROCESSES},
                      evidence_sha256={k: hashlib.sha256(v.encode()).hexdigest() for k, v in raw.items()},
                      errors=list(dict.fromkeys(errors)))
    except (OSError, RuntimeError, subprocess.TimeoutExpired) as error:
        report['errors'] = ['ANDROID_HEALTH_UNREADABLE']
        try:
            if adb('get-state').strip() != 'device':
                report['errors'].append('ANDROID_OFFLINE')
        except (OSError, RuntimeError, subprocess.TimeoutExpired):
            report['errors'].append('ANDROID_OFFLINE')
        report['read_error_type'] = type(error).__name__
    report['verified'] = not report['errors']
    return report


def require_android_health(**kwargs) -> dict:
    report = inspect_android_health(**kwargs)
    if not report['verified']:
        raise AndroidHealthError(report)
    return report
