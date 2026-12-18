#!/usr/bin/env python3
"""Build the phone profile and register or install additional APKs."""
from __future__ import annotations

import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'src'))
from osnativeworld.benchmark.device_lease import BenchmarkDeviceLease
from osnativeworld.benchmark.installation import inspect_apks
from osnativeworld.benchmark.execution_policy import audit_enabled

CATALOG = ROOT / 'src/osnativeworld/benchmark/catalog/mobile_world_catalog.json'
REGISTRY = ROOT / '.agent/local-apps/registry.json'


def bundled_apps(root=ROOT, *, check_apks=True):
    """Resolve the additional Apps shipped with the public distribution."""
    root = Path(root).resolve()
    manifest = root / 'apks/additional-apps.json'
    if not manifest.exists():
        return []
    data = json.loads(manifest.read_text())
    if data.get('protocol') != 'osnative.bundled_apps.v1' or not isinstance(data.get('apps'), list):
        raise ValueError('Invalid bundled App manifest')
    catalog = json.loads((root / 'src/osnativeworld/benchmark/catalog/mobile_world_catalog.json').read_text())
    profile = catalog['profiles']['osnative-18']
    frozen_ids = set(profile['first_party'] + profile['external'] + profile['system']) | {'osagent'}
    frozen_packages = {app['package'] for app in catalog['apps'] if app['id'] in frozen_ids} | {'org.osnative.agent'}
    identities = {app['id']: app for app in catalog['apps']}
    result, seen_ids, seen_packages = [], set(), set()
    for row in data['apps']:
        if not isinstance(row, dict) or set(row) != {'id', 'display_name', 'package', 'apk', 'sha256'}:
            raise ValueError('Bundled App fields must be id, display_name, package, apk, sha256')
        if not all(isinstance(v, str) and v.strip() for v in row.values()):
            raise ValueError('Bundled App fields must be nonempty strings')
        if not re.fullmatch(r'[a-z][a-z0-9_]{0,63}', row['id']) or not re.fullmatch(r'[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+', row['package']):
            raise ValueError('Invalid bundled App identity')
        if row['id'] in frozen_ids or row['package'] in frozen_packages:
            raise ValueError('Bundled Apps cannot replace the frozen phone or Agent')
        if row['id'] in seen_ids or row['package'] in seen_packages:
            raise ValueError('Duplicate bundled App identity')
        if row['id'] in identities and identities[row['id']]['package'] != row['package']:
            raise ValueError('Bundled App disagrees with its catalog identity')
        if not re.fullmatch(r'[0-9a-f]{64}', row['sha256']) or row['apk'] != f'apks/{row["id"]}.apk':
            raise ValueError('Invalid bundled APK path or SHA-256')
        apk = root / row['apk']
        if check_apks:
            target = _workspace_apk(root, row['id'])
            if not audit_enabled() and _workspace_build_available(target, row['package']):
                result.append({**row, 'apk': str(target), 'sha256': sha(target)})
                seen_ids.add(row['id'])
                seen_packages.add(row['package'])
                continue
            if apk.is_symlink() or not apk.is_file() or sha(apk) != row['sha256']:
                raise ValueError('App APK missing or changed: ' + row['id'] + '; run bash osnative setup')
            if apk_identity(apk) != row['package']:
                raise ValueError('Bundled APK has a different Android package: ' + row['id'])
        seen_ids.add(row['id'])
        seen_packages.add(row['package'])
        result.append({**row, 'apk': str(apk)})
    return result


def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def read_registry(path=REGISTRY):
    if not path.exists():
        return {'protocol': 'osnative.local_apps.v1', 'apps': []}
    data = json.loads(path.read_text())
    if data['protocol'] != 'osnative.local_apps.v1':
        raise ValueError('Unknown local App registry protocol')
    return data


def build_phone(app_ids=None, *, root=ROOT):
    root = Path(root).resolve()
    catalog = json.loads((root / CATALOG.relative_to(ROOT)).read_text())
    profile = catalog['profiles']['osnative-18']
    ids = profile['first_party'] + profile['external'] + profile['system']
    apps = {a['id']: a for a in catalog['apps']}
    if len(ids) != 18 or len(set(ids)) != 18:
        raise ValueError('Invalid osnative-18 roster')
    additional = [{'id': app['id'], 'install_selector': app['id']} for app in bundled_apps(root=root, check_apks=False)]
    entries = [*(apps[i] for i in ids), {'id': 'osagent', 'install_selector': 'osagent'}, *additional]
    if app_ids:
        unknown = set(app_ids) - {app['id'] for app in entries}
        if unknown:
            raise ValueError('Unknown build App: ' + ', '.join(sorted(unknown)))
        entries = [app for app in entries if app['id'] in app_ids]
    projects = {}
    for app in entries:
        if app.get('install_source') == 'system_image':
            continue
        module = app['install_selector']
        project, task = ('osagent', f':{module}:assembleDebug') if module in {'alarm', 'notes', 'collections'} else (module, ':app:assembleDebug')
        projects.setdefault(project, []).append(task)
    for project, tasks in projects.items():
        print(f'Building {project}: {", ".join(tasks)}', flush=True)
        subprocess.run(['./gradlew', *tasks, '--no-daemon', '--console=plain'], cwd=root / 'apps' / project, check=True)


def _workspace_apk(root, module):
    filename = module + '-debug.apk' if module in {'alarm', 'notes', 'collections'} else 'app-debug.apk'
    return Path(root) / 'apps' / module / 'app/build/outputs/apk/debug' / filename


def prepare_phone(root=ROOT):
    """Build missing source Apps, then verify every local APK without a device."""
    root = Path(root).resolve()
    if audit_enabled():
        return prepare_prebuilt_phone(root)
    catalog = json.loads((root / CATALOG.relative_to(ROOT)).read_text())
    profile = catalog['profiles']['osnative-18']
    ids = profile['first_party'] + profile['external'] + profile['system']
    apps = {app['id']: app for app in catalog['apps']}
    if len(ids) != 18 or len(set(ids)) != 18:
        raise ValueError('Invalid osnative-18 roster')
    entries = [apps[i] for i in ids if apps[i].get('install_source', 'workspace_apk') != 'system_image']
    entries += [{'id': 'osagent', 'package': 'org.osnative.agent', 'install_selector': 'osagent'}]
    entries += [{**app, 'install_selector': app['id']} for app in bundled_apps(root, check_apks=False)]
    missing = [app['id'] for app in entries
               if not _workspace_build_available(_workspace_apk(root, app['install_selector']), app['package'])]
    if missing:
        build_phone(missing, root=root)
    for app in entries:
        target = _workspace_apk(root, app['install_selector'])
        if not _workspace_build_available(target, app['package']):
            raise ValueError('Gradle did not produce a valid APK: ' + str(target))
    return len(entries)


def _workspace_build_available(target, package):
    """Recognize a Gradle output, preserving an explicitly built local APK."""
    metadata_path = target.with_name('output-metadata.json')
    if not target.is_file() or not metadata_path.is_file():
        return False
    metadata = json.loads(metadata_path.read_text())
    if metadata.get('provenance') == 'bundled public distribution':
        return False
    if metadata.get('artifactType', {}).get('type') != 'APK' or metadata.get('version') != 3:
        raise ValueError('Unrecognized workspace APK metadata: ' + str(metadata_path))
    if (metadata.get('applicationId') != package
            or len(metadata.get('elements', [])) != 1
            or metadata['elements'][0].get('outputFile') != target.name
            or target.is_symlink() or apk_identity(target) != package):
        raise ValueError('Workspace APK has a different build identity: ' + str(target))
    return True


def prepare_prebuilt_phone(root=ROOT):
    """Fill APK outputs from bundles; standard runs reuse explicit Gradle builds."""
    root = Path(root).resolve()
    manifest = json.loads((root / 'apks/manifest.json').read_text())
    catalog = json.loads((root / 'src/osnativeworld/benchmark/catalog/mobile_world_catalog.json').read_text())
    profile = catalog['profiles']['osnative-18']
    ids = profile['first_party'] + profile['external'] + profile['system']
    apps = {a['id']: a for a in catalog['apps']}
    entries = [apps[i] for i in ids] + [{'id': 'osagent', 'package': 'org.osnative.agent', 'install_selector': 'osagent'}]
    if len(ids) != 18 or len(set(ids)) != 18 or set(manifest) != {a['package'] for a in entries}:
        raise ValueError('Phone manifest must describe the complete 19-package profile')
    staged = []
    for app in entries:
        row = manifest[app['package']]
        source = app.get('install_source', 'workspace_apk')
        if row['app_id'] != app['id'] or row['source'] != source:
            raise ValueError('Phone manifest package identity mismatch: ' + app['id'])
        if source == 'system_image':
            continue
        module = app['install_selector']
        filename = module + '-debug.apk' if module in {'alarm', 'notes', 'collections'} else 'app-debug.apk'
        target = root / 'apps' / module / 'app/build/outputs/apk/debug' / filename
        relative = 'apks/' + app['id'] + '.apk'
        apk = root / relative
        if row['artifact'] != relative or apk.is_symlink() or not apk.is_file():
            raise ValueError('Missing bundled APK: ' + relative)
        if audit_enabled() and sha(apk) != row['sha256']:
            raise ValueError('Audit: bundled APK differs from manifest: ' + relative)
        if apk_identity(apk) != app['package']:
            raise ValueError('Bundled APK has a different Android package: ' + relative)
        if not audit_enabled() and _workspace_build_available(target, app['package']):
            continue
        staged.append((apk, target, app['package']))
    for app in bundled_apps(root):
        target = root / 'apps' / app['id'] / 'app/build/outputs/apk/debug/app-debug.apk'
        if not audit_enabled() and _workspace_build_available(target, app['package']):
            continue
        staged.append((Path(app['apk']), target, app['package']))
    for apk, target, package in staged:
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(apk, target)
        metadata = {'applicationId': package, 'elements': [{'outputFile': target.name}],
                    'provenance': 'bundled public distribution'}
        target.with_name('output-metadata.json').write_text(json.dumps(metadata, indent=2) + '\n')
    return len(staged)


def prepare_bundled_apps(root=ROOT):
    apps = bundled_apps(root)
    staged = 0
    for app in apps:
        target = Path(root) / 'apps' / app['id'] / 'app/build/outputs/apk/debug/app-debug.apk'
        if Path(app['apk']) == target:
            continue
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(app['apk'], target)
        target.with_name('output-metadata.json').write_text(json.dumps({
            'applicationId': app['package'], 'elements': [{'outputFile': target.name}],
            'provenance': 'bundled public distribution'}, indent=2) + '\n')
        staged += 1
    return staged


def apk_identity(apk):
    sdk = os.environ.get('ANDROID_SDK_ROOT') or os.environ.get('ANDROID_HOME')
    if not sdk:
        raise ValueError('Load the setup env.sh first; Android SDK is missing')
    tool = Path(sdk) / 'build-tools/37.0.0/aapt2'
    result = subprocess.run([str(tool), 'dump', 'badging', str(apk)], capture_output=True, text=True, check=True)
    match = re.search(r"^package: name='([^']+)'", result.stdout, re.M)
    if not match:
        raise ValueError('Cannot read APK package identity')
    return match.group(1)


def validate_descriptor(path):
    path = Path(path).resolve()
    data = json.loads(path.read_text())
    if set(data) != {'id', 'display_name', 'package', 'apk'}:
        raise ValueError('Descriptor requires exactly id, display_name, package, apk')
    if not all(isinstance(v, str) and v.strip() for v in data.values()):
        raise ValueError('Descriptor fields must be nonempty strings')
    if not re.fullmatch(r'[a-z][a-z0-9_]{0,63}', data['id']):
        raise ValueError('Invalid App id')
    if not re.fullmatch(r'[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+', data['package']):
        raise ValueError('Invalid package')
    catalog = json.loads(CATALOG.read_text())
    if data['id'] == 'osagent' or data['package'] == 'org.osnative.agent' or any(
        a['id'] == data['id'] or a['package'] == data['package'] for a in catalog['apps']
    ):
        raise ValueError('Local registration cannot replace catalog/Agent Apps')
    apk = (path.parent / data['apk']).resolve()
    if not apk.is_file() or apk.suffix != '.apk':
        raise ValueError('apk must point to an existing APK, relative to the descriptor or absolute')
    if apk_identity(apk) != data['package']:
        raise ValueError('Declared package differs from the APK')
    return {**data, 'apk': str(apk), 'sha256': sha(apk)}


def register(path, registry=REGISTRY):
    app = validate_descriptor(path)
    registry.parent.mkdir(parents=True, exist_ok=True)
    with registry.with_suffix('.lock').open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        data = read_registry(registry)
        if any(a['id'] == app['id'] or a['package'] == app['package'] for a in data['apps']):
            raise ValueError('App id/package already registered; preserve the existing registration')
        data['apps'].append(app)
        temp = registry.with_suffix('.tmp')
        temp.write_text(json.dumps(data, ensure_ascii=False, indent=2) + '\n')
        temp.chmod(0o600)
        temp.replace(registry)
    return app


def install_registered(serial, ids, *, registry=REGISTRY, adb='adb', include_bundled=False):
    apps = read_registry(registry)['apps']
    bundled_ids = set()
    if include_bundled:
        bundled = bundled_apps()
        bundled_ids = {app['id'] for app in bundled}
        apps = [*bundled, *apps]
        if len({app['id'] for app in apps}) != len(apps) or len({app['package'] for app in apps}) != len(apps):
            raise ValueError('Local and bundled App identities conflict; preserve the local registration')
    selected = apps if ids == ['all'] else [a for a in apps if a['id'] in ids]
    if not selected or (ids != ['all'] and {a['id'] for a in selected} != set(ids)):
        raise ValueError('No matching registered Apps')
    # Check every APK before the first install; never silently use rebuilt bytes.
    for app in selected:
        if sha(app['apk']) != app['sha256'] or apk_identity(app['apk']) != app['package']:
            raise ValueError('Registered APK changed: ' + app['id'])
    for app in selected:
        subprocess.run([adb, '-s', serial, 'install', '-r', '-t', app['apk']], check=True)
        if app['id'] in bundled_ids:
            command = [adb, '-s', serial, 'shell', 'dumpsys', 'package', app['package']]
            details = subprocess.check_output(command, text=True, timeout=30)
            permission = 'android.permission.POST_NOTIFICATIONS'
            if permission in details:
                subprocess.run([adb, '-s', serial, 'shell', 'pm', 'grant', app['package'], permission], check=True, timeout=30)
                if permission + ': granted=true' not in subprocess.check_output(command, text=True, timeout=30):
                    raise ValueError('Notification permission readback failed: ' + app['id'])
    expected = {a['package']: {'app_id': a['id'], 'sha256': a['sha256'],
                             'source': 'bundled_publication' if a['id'] in bundled_ids else 'local_registration',
                             'artifact': a['apk']} for a in selected}
    report = inspect_apks(expected, serial=serial, adb_path=adb)
    report['profile'] = 'published and registered Apps'
    if not report['verified']:
        raise ValueError('Installed local APK readback failed: ' + json.dumps(report))
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest='command', required=True)
    build = sub.add_parser('build', help='Build workspace APKs; no device/model calls')
    build.add_argument('--app', action='append', help='Build only this phone App ID; repeat to select several')
    sub.add_parser('list', help='List bundled Apps and local registrations; no device calls')
    sub.add_parser('bundled-rows', help=argparse.SUPPRESS)
    sub.add_parser('prepare-bundled', help='Stage additional prebuilt Apps without touching a device')
    reg = sub.add_parser('register', help='Validate and register an APK descriptor; does not install')
    reg.add_argument('descriptor', type=Path)
    ins = sub.add_parser('install', help='Data-preserving install and hash readback under device lease')
    ins.add_argument('ids', nargs='+', help='Bundled/registered IDs, or all')
    ins.add_argument('--serial', required=True)
    args = parser.parse_args(argv)
    if args.command == 'build':
        build_phone(args.app)
    elif args.command == 'register':
        print(json.dumps(register(args.descriptor), ensure_ascii=False, indent=2))
    elif args.command == 'list':
        print(json.dumps({**read_registry(), 'bundled_apps': bundled_apps()}, ensure_ascii=False, indent=2))
    elif args.command == 'bundled-rows':
        for app in bundled_apps(check_apks=False):
            print('\t'.join((app['id'], app['id'], app['package'], 'workspace_apk', '-', app['sha256'])))
    elif args.command == 'prepare-bundled':
        print(f'Additional phone artifacts ready: {prepare_bundled_apps()} APKs')
    else:
        with BenchmarkDeviceLease.acquire(serial=args.serial, run_id='local-app-install', runner='osnative-apps'):
            print(json.dumps(install_registered(args.serial, args.ids, include_bundled=True), indent=2))
    return 0


if __name__ == '__main__':
    try:
        raise SystemExit(main())
    except (ValueError, OSError, subprocess.SubprocessError) as exc:
        raise SystemExit(f'ERROR: {exc}') from exc
