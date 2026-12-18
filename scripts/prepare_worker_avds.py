#!/usr/bin/env python3
"""Create worker AVDs once; reuse compatible existing AVDs without changing data."""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import subprocess

from avd_config import IMAGE_PACKAGE, DEVICE_PROFILE, PHONE_DEFAULTS, configure_new_avd, read_config, validate_existing_avd


def worker_avd_names(config):
    data = json.loads(Path(config).read_text())
    if data.get('protocol') != 'osnative.worker_pool.v1' or not isinstance(data.get('workers'), list) or not data['workers']:
        raise ValueError('Expected a worker pool configuration with at least one worker')
    names = [row.get('avd') for row in data['workers']]
    if any(not isinstance(name, str) or not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._-]{0,127}', name) for name in names):
        raise ValueError('Every worker needs a simple AVD name')
    if len(set(names)) != len(names):
        raise ValueError('Every worker needs a distinct writable AVD')
    return names


def plan_avds(config, *, sdk, avd_home):
    """Return a read-only plan; do not import a runner, score model or task data."""
    plan = []
    for name in worker_avd_names(config):
        ini, folder = avd_home / (name + '.ini'), avd_home / (name + '.avd')
        if ini.is_file():
            location = read_config(ini).get('path')
            if not location or not Path(location).is_absolute():
                raise ValueError('Existing AVD has no absolute path: ' + str(ini))
            folder = Path(location)
            validate_existing_avd(folder / 'config.ini', sdk)
            action = 'reuse'
        elif folder.exists():
            raise ValueError('Unregistered AVD directory exists; use a new name: ' + str(folder))
        else:
            action = 'create'
        plan.append({'avd': name, 'action': action, 'directory': str(folder)})
    return plan


def prepare(config, *, sdk, avd_home, dry_run=False):
    sdk, avd_home = Path(sdk).expanduser().resolve(), Path(avd_home).expanduser().resolve()
    plan = plan_avds(config, sdk=sdk, avd_home=avd_home)
    if not dry_run and any(row['action'] == 'create' for row in plan):
        if not sdk.joinpath(*IMAGE_PACKAGE.split(';'), 'source.properties').is_file():
            raise ValueError('Install the pinned Android SDK first: bash osnative setup')
        candidates = sorted((sdk / 'cmdline-tools').glob('*/bin/avdmanager'))
        manager = sdk / 'cmdline-tools/23.0/bin/avdmanager'
        if not manager.is_file():
            manager = sdk / 'cmdline-tools/latest/bin/avdmanager'
        if not manager.is_file():
            manager = candidates[-1] if candidates else manager
        if not manager.is_file():
            raise ValueError('avdmanager is missing from the configured SDK; run bash osnative setup')
        avd_home.mkdir(parents=True, exist_ok=True)
        for row in plan:
            if row['action'] == 'reuse':
                continue
            # No --force or data reset; avdmanager also rejects an existing name.
            subprocess.run([str(manager), 'create', 'avd', '--name', row['avd'],
                            '--package', IMAGE_PACKAGE, '--device', DEVICE_PROFILE],
                           input='no\n', text=True, check=True,
                           env={**os.environ, 'ANDROID_AVD_HOME': str(avd_home),
                                'ANDROID_HOME': str(sdk), 'ANDROID_SDK_ROOT': str(sdk)})
            configure_new_avd(Path(row['directory']) / 'config.ini')
            validate_existing_avd(Path(row['directory']) / 'config.ini', sdk)
    return {'image': IMAGE_PACKAGE, 'phone': PHONE_DEFAULTS, 'avds': plan,
            'dry_run': dry_run, 'device_boots': 0, 'model_calls': 0}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--config', type=Path, required=True)
    parser.add_argument('--sdk', type=Path)
    parser.add_argument('--avd-home', type=Path)
    parser.add_argument('--dry-run', action='store_true')
    args = parser.parse_args(argv)
    sdk = args.sdk or os.environ.get('ANDROID_SDK_ROOT') or os.environ.get('ANDROID_HOME')
    if not sdk:
        parser.error('Source the installed env.sh first, or provide --sdk')
    avd_home = args.avd_home or os.environ.get('ANDROID_AVD_HOME') or (Path(os.environ.get('ANDROID_USER_HOME', str(Path.home() / '.android'))) / 'avd')
    try:
        result = prepare(args.config, sdk=sdk, avd_home=avd_home, dry_run=args.dry_run)
    except (ValueError, OSError, subprocess.CalledProcessError) as exc:
        parser.error(str(exc))
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
