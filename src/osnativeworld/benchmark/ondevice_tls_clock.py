"""Provision real TLS time without changing the Android experiment clock."""

import base64
import json
import re
import time

from .ondevice_runtime import DEVICE_STATE


def synchronize_tls_clock(device):
    started = time.time()
    raw = device.command('exec-out', 'su', '0', 'cat',
                         '/proc/sys/kernel/random/boot_id', '/proc/uptime')
    finished = time.time()
    boot_id, uptime = raw.splitlines()
    boot_ms = int(float(uptime.split()[0]) * 1000)
    if not re.fullmatch(r'[0-9a-f-]{36}', boot_id) or finished - started > 5:
        raise ValueError('could not establish a bounded TLS clock anchor')
    path = DEVICE_STATE + '/tls-clock.json'
    old = device.command('exec-out', 'su', '0', 'sh', '-c',
                         f'if [ -f {path} ]; then cat {path}; fi')
    if old:
        previous = json.loads(old)
        elapsed = boot_ms - previous['boottime_ms']
        estimated = previous['epoch_ms'] + elapsed
        if (previous['boot_id'] == boot_id and 0 <= elapsed < 86400000 and
                abs(estimated - finished * 1000) < 5000):
            return False
    anchor = {'boot_id': boot_id, 'boottime_ms': boot_ms,
              'epoch_ms': int((started + finished) * 500),
              'uncertainty_ms': int((finished - started) * 1000) + 10}
    encoded = base64.b64encode((json.dumps(anchor) + '\n').encode()).decode()
    owner = device.command('exec-out', 'su', '0', 'stat', '-c', '%u:%g', DEVICE_STATE + '/ondevice.env')
    if not re.fullmatch(r'[0-9]+:[0-9]+', owner):
        raise ValueError('invalid TLS clock file owner')
    device.command('shell', 'su', '0', 'sh', '-s', input=(
        'set -eu\numask 077\n'
        f'printf %s {encoded} | base64 -d > {path}.incoming\n'
        f'chown {owner} {path}.incoming\n'
        f'mv {path}.incoming {path}\n'
        f'restorecon -F {path}\n'
    ))
    return True
