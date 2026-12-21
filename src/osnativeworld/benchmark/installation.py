"""Read-only APK admission checks for the benchmark's declared phone profile."""
from __future__ import annotations

import hashlib
import json
from pathlib import Path
import re
import subprocess
from typing import Any


ROOT = Path(__file__).resolve().parents[3]
CATALOG = Path('src/osnativeworld/benchmark/catalog/mobile_world_catalog.json')
_PACKAGE = re.compile(r'[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+')
_SHA256 = re.compile(r'[0-9a-f]{64}')


def expected_apks(repository_root: Path = ROOT, *, include_agent: bool = True) -> dict[str, dict[str, Any]]:
    """Resolve the full phone profile, including the Agent, without installing it."""
    catalog = json.loads((repository_root / CATALOG).read_text())
    profile = catalog['profiles']['osnative-18']
    ids = profile['first_party'] + profile['external'] + profile['system']
    if len(ids) != 18 or len(set(ids)) != 18:
        raise ValueError('osnative-18 must identify 18 distinct Apps')
    apps = {app['id']: app for app in catalog['apps']}
    entries = [apps[app_id] for app_id in ids]
    if include_agent:
        entries.append({'id': 'osagent', 'package': 'org.osnative.agent', 'install_selector': 'osagent'})
    result = {}
    for app in entries:
        package = app['package']
        if not _PACKAGE.fullmatch(package) or package in result:
            raise ValueError('invalid or duplicate profile package')
        source = app.get('install_source', 'workspace_apk')
        artifact = None
        if source == 'system_image':
            digest = app['frozen_apk_sha256']
        elif source == 'workspace_apk':
            directory = (repository_root / 'apps' / app['install_selector'] / 'app/build/outputs/apk/debug').resolve()
            if not directory.is_relative_to(repository_root.resolve() / 'apps'):
                raise ValueError('APK build directory is outside the repository')
            metadata = json.loads((directory / 'output-metadata.json').read_text())
            if metadata['applicationId'] != package or len(metadata['elements']) != 1:
                raise ValueError(f'unexpected APK build identity: {package}')
            path = (directory / metadata['elements'][0]['outputFile']).resolve()
            if path.parent != directory:
                raise ValueError('APK output must be in its build directory')
            digest = hashlib.sha256(path.read_bytes()).hexdigest()
            artifact = str(path.relative_to(repository_root.resolve()))
        else:
            raise ValueError(f'unsupported APK installation source: {source}')
        if not isinstance(digest, str) or not _SHA256.fullmatch(digest):
            raise ValueError(f'missing SHA-256 for {package}')
        result[package] = {'app_id': app['id'], 'source': source, 'artifact': artifact, 'sha256': digest}
    return result


def inspect_apks(expected: dict[str, dict[str, Any]], *, serial: str, adb_path: str = 'adb') -> dict[str, Any]:
    """A missing package, unreadable APK or hash mismatch is an explicit failure."""
    if not re.fullmatch(r'[A-Za-z0-9._:-]+', serial):
        raise ValueError('invalid Android serial')

    def adb(*args: str) -> str:
        completed = subprocess.run([adb_path, '-s', serial, *args], text=True, capture_output=True, timeout=30)
        if completed.returncode:
            raise RuntimeError(f'ADB read failed (exit {completed.returncode})')
        return completed.stdout.strip()

    checks = []
    for package, reference in expected.items():
        if not _PACKAGE.fullmatch(package) or not _SHA256.fullmatch(reference.get('sha256', '')):
            raise ValueError('invalid expected APK identity')
        row = {'package': package, 'expected': reference, 'installed_sha256': None, 'verified': False, 'error': None}
        checks.append(row)
        try:
            paths = adb('shell', 'pm', 'path', package).splitlines()
            if len(paths) != 1 or not paths[0].startswith('package:/'):
                raise ValueError('missing package or unsupported split APK')
            path = paths[0][8:]
            # ADB shell arguments are parsed remotely; accept only plain APK paths.
            if not re.fullmatch(r'/[A-Za-z0-9_./=+~-]+\.apk', path) or '..' in Path(path).parts:
                raise ValueError('invalid installed APK path')
            digest = adb('exec-out', 'su', '0', 'sha256sum', path).split()[0]
            if not _SHA256.fullmatch(digest):
                raise ValueError('invalid installed APK SHA-256')
            row['installed_sha256'] = digest
            row['verified'] = digest == reference['sha256']
            if not row['verified']:
                row['error'] = 'installed_apk_differs_from_expected_build'
        except (RuntimeError, ValueError, IndexError, OSError, subprocess.TimeoutExpired) as error:
            row['error'] = f'{type(error).__name__}: {error}'
    return {'verified': bool(checks) and all(row['verified'] for row in checks), 'serial': serial,
            'profile': 'osnative-18 plus Agent' if 'org.osnative.agent' in expected else 'osnative-18', 'model_calls': 0,
            'scope': 'Installed APK bytes versus local build outputs and pinned system-image APKs; not a full functional test or a source-build reproducibility claim.',
            'checks': checks}


def inspect_available_phone(*, serial, adb_path='adb', repository_root=ROOT, additional_packages=()):
    """Normal startup: connected, booted, required packages installed; no APK hashing."""
    if not re.fullmatch(r'[A-Za-z0-9._:-]+', serial):
        raise ValueError('invalid Android serial')
    result = {'verified': False, 'serial': serial, 'model_calls': 0,
              'validation': 'standard', 'checks': [],
              'scope': 'ADB connectivity, boot completion and required package presence; no historical hash or launcher audit.'}
    try:
        def adb(*args):
            return subprocess.run([adb_path, '-s', serial, *args], text=True,
                                  capture_output=True, timeout=30, check=True).stdout.strip()
        if adb('get-state') != 'device':
            raise ValueError('Android is not online')
        if adb('shell', 'getprop', 'sys.boot_completed') != '1':
            raise ValueError('Android has not finished booting')
        catalog = json.loads((repository_root / CATALOG).read_text())
        profile = catalog['profiles']['osnative-18']
        ids = profile['first_party'] + profile['external'] + profile['system']
        apps = {a['id']: a for a in catalog['apps']}
        required = list(dict.fromkeys([apps[i]['package'] for i in ids] + ['org.osnative.agent', *additional_packages]))
        installed = {line.removeprefix('package:') for line in adb('shell', 'pm', 'list', 'packages').splitlines()}
        result['checks'] = [{'package': p, 'verified': p in installed,
                             'error': None if p in installed else 'required_package_missing'} for p in required]
        result['verified'] = all(c['verified'] for c in result['checks'])
    except (ValueError, OSError, subprocess.SubprocessError) as error:
        result['error'] = str(error)
    return result


def inspect_benchmark_installation(*, serial: str, adb_path: str = 'adb', repository_root: Path = ROOT) -> dict[str, Any]:
    from .execution_policy import audit_enabled
    if not audit_enabled():
        return inspect_available_phone(serial=serial, adb_path=adb_path, repository_root=repository_root)
    try:
        expected = expected_apks(repository_root)
    except (ValueError, KeyError, TypeError, OSError) as error:
        return {'verified': False, 'serial': serial, 'model_calls': 0, 'checks': [],
                'error': f'expected_build_unavailable: {type(error).__name__}: {error}'}
    result = inspect_apks(expected, serial=serial, adb_path=adb_path)
    from .app_boundary import inspect_app_boundary
    try:
        boundary = inspect_app_boundary(serial=serial, adb_path=adb_path, repository_root=repository_root)
    except (RuntimeError, ValueError, OSError, subprocess.TimeoutExpired) as error:
        boundary = {'verified': False, 'error': str(error)}
    result['app_boundary'] = boundary
    result['verified'] = result['verified'] and boundary['verified']
    # Matching bytes cannot admit a phone with an ANR dialog or an unhealthy
    # framework. This common gate contains no subject/controller state.
    from .device_health import inspect_android_health
    health = inspect_android_health(serial=serial, adb_path=adb_path)
    result['android_health'] = health
    result['verified'] = result['verified'] and health['verified']
    result['catalog_sha256'] = hashlib.sha256((repository_root / CATALOG).read_bytes()).hexdigest()
    return result
