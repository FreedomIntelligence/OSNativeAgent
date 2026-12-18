"""Refresh installed runtime code while retaining its dependencies and state."""
from __future__ import annotations

from contextlib import nullcontext
import hashlib
import io
import json
from pathlib import Path
import re
import shlex
import subprocess
import tarfile
import tempfile
import uuid

import yaml

from osnativeworld.benchmark.device_lease import BenchmarkDeviceLease
from osnativeworld.benchmark.ondevice_runtime import DEVICE_RUNTIME, OnDeviceRuntime


CODE_PATHS = ('start.mjs', 'dsh-osnative/package.json', 'dsh-osnative/lib',
              'dsh-osnative/skills', 'profile/package.json', 'profile/cordis.yml',
              'profile/cordis.patch.yml')
SAFE_PATH = re.compile(r'[A-Za-z0-9._/-]+')


def compiled_code(root):
    """An incremental build also serves standalone start, not only the pool."""
    runtime = Path(root) / 'runtime'
    compiler = runtime / 'node_modules/typescript/bin/tsc'
    if not compiler.is_file():
        raise ValueError('Runtime compiler missing; run bash osnative setup')
    subprocess.run(['node', str(compiler), '-b', 'dsh-osnative/tsconfig.json'],
                   cwd=runtime, check=True)
    if not (runtime / 'dsh-osnative/lib/index.js').is_file():
        raise ValueError('Runtime compilation did not produce lib/index.js')
    files = {}
    for name in CODE_PATHS:
        path = runtime / name
        if not path.exists() or path.is_symlink():
            raise ValueError('Missing or linked runtime code: ' + name)
        candidates = sorted(path.rglob('*')) if path.is_dir() else [path]
        for file in candidates:
            if file.name == '.tsbuildinfo':
                continue
            if file.is_symlink():
                raise ValueError('Linked runtime code cannot be synchronized')
            if not file.is_file():
                continue
            relative = file.relative_to(runtime).as_posix()
            if not SAFE_PATH.fullmatch(relative) or '..' in Path(relative).parts:
                raise ValueError('Unsafe runtime code filename')
            files[relative] = file.read_bytes()
    return files


def code_hashes(files):
    # Deployment freshness only; these never enter task or scoring identities.
    return {name: hashlib.sha256(content).hexdigest() for name, content in files.items()}


def installed_hashes(device):
    names = ' '.join(shlex.quote(name) for name in CODE_PATHS)
    script = (f'cd {shlex.quote(DEVICE_RUNTIME)}\n'
              f'find {names} -type f ! -name .tsbuildinfo -exec sha256sum {{}} \\;\n')
    raw = device.command('shell', 'su', '0', 'sh', '-s', input=script)
    result = {}
    for line in raw.splitlines():
        matched = re.fullmatch(r'([0-9a-f]{64})  ([A-Za-z0-9._/-]+)', line)
        if matched is None or matched[2] in result:
            raise ValueError('Cannot verify installed runtime code')
        result[matched[2]] = matched[1]
    return result


def compatible_dependencies(device, files, root):
    for name in ('dsh-osnative/package.json', 'profile/package.json'):
        expected = json.loads(files[name])
        installed = json.loads(device.command('exec-out', 'su', '0', 'cat', DEVICE_RUNTIME + '/' + name))
        if (not isinstance(expected.get('dependencies'), dict)
                or installed.get('dependencies') != expected['dependencies']):
            raise ValueError('Runtime dependencies changed; rebuild and deploy the full runtime payload before starting')
    # Packaging promotes the framework's host devDependencies to production.
    # Compare their pins, never replace that device package.json with the host
    # version or pretend a changed framework is merely a plugin code update.
    host = json.loads((Path(root) / 'runtime/package.json').read_text())
    expected = dict(host.get('dependencies', {}))
    expected.update({name: version for name, version in host.get('devDependencies', {}).items()
                     if name.startswith('@deepseek-ai/')})
    installed = json.loads(device.command('exec-out', 'su', '0', 'cat', DEVICE_RUNTIME + '/package.json'))
    actual = installed.get('dependencies')
    if not isinstance(actual, dict) or any(actual.get(name) != version for name, version in expected.items()):
        raise ValueError('Runtime framework dependencies changed; rebuild and deploy the full runtime payload before starting')
    # Version pins alone do not identify a patched dependency. Read the lock
    # installed beside node_modules, since incremental sync preserves that tree.
    host_lock = yaml.safe_load((Path(root) / 'runtime/pnpm-lock.yaml').read_text())
    installed_lock = yaml.safe_load(device.command(
        'exec-out', 'su', '0', 'cat', DEVICE_RUNTIME + '/node_modules/.pnpm/lock.yaml'))
    if (not isinstance(host_lock, dict) or not isinstance(installed_lock, dict)
            or installed_lock.get('patchedDependencies', {}) != host_lock.get('patchedDependencies', {})):
        raise ValueError('Runtime dependency patches changed; rebuild and deploy the full runtime payload before starting')


def runtime_listening(device):
    raw = device.command('exec-out', 'su', '0', 'cat', '/proc/net/tcp', '/proc/net/tcp6')
    return any(len(parts := line.split()) > 3 and parts[3] == '0A'
               and parts[1].upper().endswith((':923D', ':923E')) for line in raw.splitlines())


def assert_idle(device):
    if not runtime_listening(device):
        # No server is expected between pool runs, but a starting/hung process
        # is not evidence that there is no active work.
        running = device.command('shell', 'su', '0', 'sh', '-s', input=(
            "pgrep -f '[p]root.*osnative-runtime/ondevice/start-runtime.sh|[n]ode start.mjs' || true\n"))
        if running:
            raise ValueError('Runtime process is present but cannot report whether its sessions are idle')
        return
    with OnDeviceRuntime(device.serial, device.adb) as connection:
        def read_idle():
            status = connection.client.status()
            directory = connection.client.sessions()
            if status.status_code != 200 or directory.status_code != 200:
                raise ValueError('Runtime status unavailable; refusing code replacement')
            ids = directory.body.get('session_ids')
            if not isinstance(ids, list) or any(not isinstance(value, str) for value in ids):
                raise ValueError('Runtime session directory invalid')
            if status.body.get('busy') is True:
                raise ValueError('Runtime is busy; finish the active task before restarting')
            runtime = status.body.get('runtime')
            if isinstance(runtime, dict) and 'activity' in runtime:
                activity = runtime['activity']
                pending = activity.get('pending') if isinstance(activity, dict) else None
                if (not isinstance(activity, dict)
                        or activity.get('protocol') != 'osnativeworld.runtime_activity.v1'
                        or type(activity.get('idle')) is not bool
                        or not isinstance(pending, dict) or not pending
                        or any(type(value) is not int or value < 0 for value in pending.values())
                        or activity['idle'] != (not any(pending.values()))):
                    raise ValueError('Runtime activity status invalid; refusing code replacement')
                if not activity['idle']:
                    raise ValueError('Runtime has pending work; finish notification processing before restarting')
            for session in ids:
                response = connection.client.session_events(session, after=0, wait_ms=0)
                body = response.body
                if (response.status_code != 200 or body.get('session_id') != session
                        or body.get('active') is not False or body.get('state') not in {'idle', 'error'}):
                    raise ValueError('Runtime has an active, pending or waiting-user session; refusing restart')
            return status.body

        status = read_idle()
        if status.get('agent_enabled') is not False:
            disabled = connection.client.control('disable')
            if disabled.status_code != 200 or disabled.body.get('ok') is not True:
                raise ValueError('Cannot pause idle runtime input before code replacement')
            status = read_idle()
            if status.get('agent_enabled') is not False:
                raise ValueError('Runtime did not pause input before code replacement')


def rollback_script(runtime, incoming):
    targets = ' '.join(shlex.quote(name) for name in CODE_PATHS)
    return f'''set -eu
runtime={shlex.quote(str(runtime))}
incoming={shlex.quote(str(incoming))}
for name in {targets}; do
    if [ -e "$incoming/backup/$name" ]; then
        rm -rf "$runtime/$name"
        mkdir -p "$(dirname "$runtime/$name")"
        mv "$incoming/backup/$name" "$runtime/$name"
    elif [ -e "$incoming/new/$name" ]; then
        rm -rf "$runtime/$name"
    fi
done
'''


def promotion_script(runtime, incoming, owner, expected=None):
    """Replace only explicit code slots; a failed promotion restores old code."""
    if not re.fullmatch(r'[0-9]+:[0-9]+', owner):
        raise ValueError('Invalid Termux ownership')
    runtime, incoming = shlex.quote(str(runtime)), shlex.quote(str(incoming))
    targets = ' '.join(shlex.quote(name) for name in CODE_PATHS)
    checks = ''.join(f'test "$(sha256sum "$runtime/{name}" | cut -d " " -f 1)" = {shlex.quote(digest)}\n'
                     for name, digest in (expected or {}).items())
    return f'''set -eu
runtime={runtime}
incoming={incoming}
owner={shlex.quote(owner)}
mkdir -p "$incoming/backup" "$incoming/new"
rollback() {{
    for name in {targets}; do
        if [ -e "$incoming/backup/$name" ]; then
            rm -rf "$runtime/$name"
            mkdir -p "$(dirname "$runtime/$name")"
            mv "$incoming/backup/$name" "$runtime/$name"
        elif [ -e "$incoming/new/$name" ]; then
            rm -rf "$runtime/$name"
        fi
    done
}}
trap rollback EXIT HUP INT TERM
chown -R "$owner" "$incoming/payload"
restorecon -DRF "$incoming/payload"
for name in {targets}; do
    mkdir -p "$(dirname "$incoming/backup/$name")" "$(dirname "$incoming/new/$name")"
    if [ -e "$runtime/$name" ]; then
        mv "$runtime/$name" "$incoming/backup/$name"
    else
        : > "$incoming/new/$name"
    fi
    mv "$incoming/payload/$name" "$runtime/$name"
    chown -R "$owner" "$runtime/$name"
    restorecon -DRF "$runtime/$name"
done
test -f "$runtime/start.mjs"
test -f "$runtime/dsh-osnative/lib/index.js"
{checks}
trap - EXIT HUP INT TERM
'''


def sync_ondevice_runtime_code(device, root, *, lease_held=False):
    lease = nullcontext() if lease_held else BenchmarkDeviceLease.acquire(
        serial=device.serial, run_id='runtime-code-sync', runner='runtime-code-sync')
    with lease:
        files = compiled_code(root)
        compatible_dependencies(device, files, root)
        assert_idle(device)
        expected = code_hashes(files)
        if installed_hashes(device) == expected:
            return {'updated': False, 'code_files': len(files), 'state_preserved': True,
                    'dependencies_preserved': True}
        owner = device.command('exec-out', 'su', '0', 'stat', '-c', '%u:%g', '/data/data/com.termux')
        if not re.fullmatch(r'[0-9]+:[0-9]+', owner):
            raise ValueError('Cannot establish Termux ownership')
        identifier = uuid.uuid4().hex
        upload = '/data/local/tmp/osnative-runtime-code-' + identifier + '.tar'
        incoming = str(Path(DEVICE_RUNTIME).parent / ('osnative-runtime-code-' + identifier))
        with tempfile.TemporaryDirectory(prefix='osnative-runtime-code-') as temporary:
            archive = Path(temporary) / 'code.tar'
            with tarfile.open(archive, 'w') as stream:
                for name, content in files.items():
                    entry = tarfile.TarInfo(name)
                    entry.size, entry.mode = len(content), 0o600
                    stream.addfile(entry, io.BytesIO(content))
            device.command('push', str(archive), upload, timeout=60)
            cleanup_safe, promotion_attempted = False, False
            try:
                device.command('shell', 'su', '0', 'sh', '-s', input=(
                    f'set -eu\nmkdir -p {shlex.quote(incoming)}/payload\n'
                    f'tar -xf {shlex.quote(upload)} -C {shlex.quote(incoming)}/payload\n'))
                # Recheck after staging, then stop the launcher before changing
                # executable files. No new Agent task can be admitted here.
                assert_idle(device)
                device.command('shell', 'su', '0', 'sh', '-s', timeout=40, input=(
                    "set -eu\npkill -f '[p]root.*osnative-runtime/ondevice/start-runtime.sh' || true\n"
                    "pkill -f '[n]ode start.mjs' || true\n"
                    "for n in $(seq 1 30); do\n"
                    " if ! grep -qi ':923[DE] .* 0A ' /proc/net/tcp /proc/net/tcp6; then exit 0; fi\n"
                    " sleep 1\ndone\necho 'Runtime did not stop' >&2\nexit 1\n"))
                promotion_attempted = True
                device.command('shell', 'su', '0', 'sh', '-s', timeout=60,
                               input=promotion_script(DEVICE_RUNTIME, incoming, owner, expected))
                if installed_hashes(device) != expected:
                    raise ValueError('Runtime code readback differs from the staged payload; refusing startup')
                cleanup_safe = True
            except Exception:
                if promotion_attempted:
                    try:
                        device.command('shell', 'su', '0', 'sh', '-s', timeout=60,
                                       input=rollback_script(DEVICE_RUNTIME, incoming))
                        cleanup_safe = True
                    except Exception:
                        raise ValueError('Runtime update failed and rollback could not be verified; '
                                         'backup retained at ' + incoming) from None
                else:
                    cleanup_safe = True  # No installed code was touched.
                raise
            finally:
                device.command('shell', 'su', '0', 'sh', '-s', input=(
                    f'rm -f {shlex.quote(upload)}\n'
                    + (f'rm -rf {shlex.quote(incoming)}\n' if cleanup_safe else '')))
        return {'updated': True, 'code_files': len(files), 'state_preserved': True,
                'dependencies_preserved': True}
