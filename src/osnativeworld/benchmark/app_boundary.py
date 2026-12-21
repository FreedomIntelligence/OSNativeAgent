"""Shared device launcher boundary; never filters observations inside a subject."""
from __future__ import annotations
import json
import re
import shlex
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
CATALOG = Path('src/osnativeworld/benchmark/catalog/mobile_world_catalog.json')
# Execution hosts and Android navigation, not additional benchmark products.
INFRASTRUCTURE = frozenset({
    'com.android.settings', 'com.google.android.apps.nexuslauncher',
    'com.android.launcher3', 'com.android.launcher', 'org.osnative.agent',
    'com.termux', 'com.termux.boot',
})
COMPONENT = re.compile(r'^[A-Za-z][A-Za-z0-9_.]*/[A-Za-z0-9_.$]+$')


def roster(root=ROOT, profile='osnative-18'):
    if profile not in ('osnative-18', 'dynamicworld-13'):
        raise ValueError('unsupported phone profile')
    catalog = json.loads((Path(root) / CATALOG).read_text())
    selected = catalog['profiles'][profile]
    ids = set(selected['first_party'] + selected['external'] + selected['system'])
    return {app['package'] for app in catalog['apps'] if app['id'] in ids}


def parse_launchers(output):
    components = sorted({line.strip() for line in output.splitlines() if COMPONENT.fullmatch(line.strip())})
    if not components:
        raise ValueError('launcher query returned no parseable components')
    return components


def classify(components, required):
    visible = {c.split('/')[0] for c in components}
    extras = [c for c in components if c.split('/')[0] not in required | INFRASTRUCTURE]
    missing = sorted(required - visible)
    return {'verified': not missing, 'extra_launcher_policy': 'record_only',
            'warnings': ['extra_launchers_visible'] if extras else [], 'unexpected_launchers': extras,
            'missing_roster_packages': missing, 'visible_packages': sorted(visible),
            'infrastructure_packages': sorted(visible & INFRASTRUCTURE),
            'scope': 'Shared Android launcher surface, including system_apps_list; not package uninstall or a sandbox against explicit component intents.'}


def inspect_app_boundary(*, serial, adb_path='adb', repository_root=ROOT, profile='osnative-18', normalize=False):
    if not re.fullmatch(r'[A-Za-z0-9._:-]+', serial):
        raise ValueError('invalid Android serial')
    def command(*args):
        result = subprocess.run([adb_path, '-s', serial, *args], capture_output=True, text=True, timeout=30)
        if result.returncode:
            raise RuntimeError(f'Android boundary command failed: {result.stderr[:300]}')
        return result.stdout.strip()
    def query():
        return parse_launchers(command('shell', 'cmd', 'package', 'query-activities', '--brief',
                              '-a', 'android.intent.action.MAIN', '-c', 'android.intent.category.LAUNCHER'))
    required = roster(repository_root, profile)
    before = classify(query(), required)
    changes = []
    enabled = []
    if normalize:
        if command('shell', 'getprop', 'ro.kernel.qemu') != '1':
            raise ValueError('normalization is limited to emulators')
        if before['missing_roster_packages']:
            all_components = parse_launchers(command('shell', 'cmd', 'package', 'query-activities', '--brief',
                '--query-flags', '512', '-a', 'android.intent.action.MAIN', '-c', 'android.intent.category.LAUNCHER'))
            for component in all_components:
                if component.split('/')[0] in before['missing_roster_packages']:
                    command('shell', 'su', '0', 'pm', 'enable', '--user', '0', shlex.quote(component))
                    enabled.append(component)
        # Extra launchers are observational only: do not hide them or fail admission.
    result = classify(query(), required) if normalize else before
    return {**result, 'serial': serial, 'profile': profile, 'before': before if normalize else None,
            'disabled_components': changes, 'enabled_roster_components': enabled, 'model_calls': 0}
