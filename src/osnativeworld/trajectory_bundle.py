"""Copy a captured scene's raw model traffic and Session logs off its device.

On-device runs keep every model request in the runtime's training archive and
every Session's authoritative event log in the runtime state; the capture only
holds a filtered trajectory. This module copies, per scene:

    raw/<scene>/requests/<date>/<call_id>/<attempt_id>/{request.body,response.body,events.jsonl}
    raw/<scene>/requests/<date>/<call_id>/call.jsonl
    raw/<scene>/sessions/<session_id>.session.jsonl.zstd
    raw/<scene>/bundle.json

The device's request index (`runs/_requests/model-http.jsonl`, copied into the
capture at scene end) is appended in order and a device runs one scene at a
time, so the scene's calls are the suffix starting at its first Session.
"""
from __future__ import annotations

import io
import shutil
import json
import subprocess
import tarfile
from collections import Counter
from pathlib import Path

from .request_costs import read_request_ledger

DEVICE_STATE = ('/data_mirror/data_ce/null/0/com.termux/files/usr/var/lib/proot-distro/'
                'containers/debian/rootfs/root/osnative-state')
SESSION_DIR = 'sessions/--root-osnative-runtime--'


def scene_dirs(capture: Path, scenes: list[str] | None = None):
    """Yield (scene, attempt_dir, scene_dir) for the last attempt of each scene."""
    for scene_root in sorted((capture / 'attempts').iterdir()):
        if not scene_root.is_dir() or (scenes and scene_root.name not in scenes):
            continue
        attempts = sorted(path for path in scene_root.iterdir() if path.is_dir())
        if not attempts:
            continue
        attempt = attempts[-1]
        scene_dir = attempt / 'run/scenes' / scene_root.name
        if scene_dir.is_dir():
            yield scene_root.name, attempt, scene_dir


def _experiment(attempt: Path) -> dict:
    data = json.loads((attempt / 'input.json').read_text())
    return data.get('experiment') or {}


def scene_deployment(attempt: Path) -> str:
    return _experiment(attempt).get('deployment') or 'ondevice'


def scene_serial(attempt: Path) -> str:
    data = json.loads((attempt / 'input.json').read_text())
    serial = data.get('serial') or (data.get('experiment') or {}).get('serial')
    if not isinstance(serial, str) or not serial:
        raise ValueError(f'No device serial recorded for {attempt}')
    return serial


def scene_runs(scene_dir: Path, attempt: Path | None = None) -> Path:
    """The scene's trajectory directory: the capture copy, else the host worker's live one."""
    if (scene_dir / 'runs/_requests/model-http.jsonl').exists():
        return scene_dir / 'runs'
    experiment = _experiment(attempt) if attempt else {}
    if experiment.get('trajectory_root'):
        return Path(experiment['trajectory_root'])
    return scene_dir / 'runs'


def scene_sessions(scene_dir: Path, runs: Path | None = None) -> list[str]:
    """This attempt's Sessions: the training index when it names them, else the trajectory folders."""
    index = scene_dir / 'training-index.json'
    if index.exists():
        named = json.loads(index.read_text()).get('session_ids')
        if named:
            return sorted(named)
    return sorted(path.name for path in (runs or scene_dir / 'runs').glob('osa_*') if path.is_dir())


def scene_calls(scene_dir: Path, runs: Path | None = None, *, stop_at_foreign: bool = False) -> dict[str, dict]:
    """call_id -> {component, session_id} for this scene's model calls.

    A capture copy of the request index ends with its scene. A host worker's
    live index keeps going, so stop_at_foreign ends at the first call of a
    Session from another attempt."""
    runs = runs or scene_dir / 'runs'
    index = runs / '_requests/model-http.jsonl'
    sessions = set(scene_sessions(scene_dir, runs))
    if not sessions:
        return {}
    rows, start, end, _ = read_request_ledger(index, sessions)
    calls: dict[str, dict] = {}
    for row in rows[start:end if stop_at_foreign else len(rows)]:
        if stop_at_foreign and row.get('session_id') and row['session_id'] not in sessions:
            break
        call_id = row.get('call_id')
        if isinstance(call_id, str) and call_id:
            calls.setdefault(call_id, {'component': row.get('component'), 'session_id': row.get('session_id')})
    return calls


def _adb(serial: str, *args: str, adb: str = 'adb', timeout: int = 600) -> bytes:
    result = subprocess.run([adb, '-s', serial, *args], capture_output=True, timeout=timeout)
    if result.returncode != 0:
        raise RuntimeError(f'adb {" ".join(args[:3])} failed: {result.stderr.decode(errors="replace")[:300]}')
    return result.stdout


def pull_scene(scene_dir: Path, serial: str, dest: Path, *, adb: str = 'adb') -> dict:
    """Copy one scene's request archive and Session logs; returns its manifest."""
    calls = scene_calls(scene_dir)
    sessions = scene_sessions(scene_dir)
    requests = dest / 'requests'
    requests.mkdir(parents=True, exist_ok=True)
    found: set[str] = set()
    ids = sorted(calls)
    for start in range(0, len(ids), 200):
        batch = ids[start:start + 200]
        globs = ' '.join(f'*/{call_id}' for call_id in batch)
        script = f'cd {DEVICE_STATE}/training && tar cf - {globs} 2>/dev/null'
        data = _adb(serial, 'exec-out', f"su 0 sh -c '{script}'", adb=adb)
        if not data:
            continue
        with tarfile.open(fileobj=io.BytesIO(data)) as archive:
            members = [m for m in archive.getmembers()
                       if not m.name.startswith('/') and '..' not in Path(m.name).parts and (m.isfile() or m.isdir())]
            archive.extractall(requests, members=members, filter='data')
            found.update(Path(m.name).parts[1] for m in members if len(Path(m.name).parts) > 1)
    session_root = dest / 'sessions'
    session_root.mkdir(parents=True, exist_ok=True)
    copied = []
    for session_id in sessions:
        data = _adb(serial, 'exec-out', f'su 0 cat {DEVICE_STATE}/{SESSION_DIR}/{session_id}/session.jsonl.zstd', adb=adb)
        if data:
            (session_root / f'{session_id}.session.jsonl.zstd').write_bytes(data)
            copied.append(session_id)
    return _finish(dest, scene_dir, scene_dir / 'runs', calls, found, sessions, copied,
                   {'deployment': 'ondevice', 'serial': serial})


def copy_scene_host(scene_dir: Path, attempt: Path, dest: Path) -> dict:
    """Host deployment: the runtime archive and Session store are local directories."""
    experiment = _experiment(attempt)
    runs = scene_runs(scene_dir, attempt)
    training, state = Path(experiment['training_dir']), Path(experiment['state_home'])
    calls = scene_calls(scene_dir, runs, stop_at_foreign=runs != scene_dir / 'runs')
    sessions = scene_sessions(scene_dir, runs)
    requests = dest / 'requests'
    found: set[str] = set()
    for call_id in sorted(calls):
        for source in training.glob(f'*/{call_id}'):
            shutil.copytree(source, requests / source.parent.name / call_id, dirs_exist_ok=True)
            found.add(call_id)
    session_root = dest / 'sessions'
    session_root.mkdir(parents=True, exist_ok=True)
    copied = []
    for session_id in sessions:
        for source in (state / 'sessions').glob(f'*/{session_id}/session.jsonl.zstd'):
            shutil.copy2(source, session_root / f'{session_id}.session.jsonl.zstd')
            copied.append(session_id)
            break
    return _finish(dest, scene_dir, runs, calls, found, sessions, copied, {'deployment': 'host', 'training_dir': str(training)})


def bundle_scene(scene_dir: Path, attempt: Path, dest: Path, *, adb: str = 'adb') -> dict:
    if scene_deployment(attempt) == 'host':
        return copy_scene_host(scene_dir, attempt, dest)
    return pull_scene(scene_dir, scene_serial(attempt), dest, adb=adb)


def _finish(dest, scene_dir, runs, calls, found, sessions, copied, source) -> dict:
    """Keep the side-call logs with the bundle so datasets rebuild without the capture."""
    for rel in ('_routing/router.jsonl', '_memory/memory.jsonl', '_notification_triage/decisions.jsonl'):
        if (runs / rel).exists():
            (dest / 'logs' / rel).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(runs / rel, dest / 'logs' / rel)
    manifest = {
        'protocol': 'osnative.trajectory_bundle.v1',
        'scene': scene_dir.name, **source, 'capture_scene_dir': str(scene_dir), 'runs_dir': str(runs),
        'calls_indexed': len(calls), 'calls_copied': len(found & set(calls)),
        'missing_calls': sorted(set(calls) - found),
        'components': dict(Counter(row['component'] for row in calls.values())),
        'sessions': sessions, 'session_logs_copied': copied,
    }
    (dest / 'bundle.json').write_text(json.dumps(manifest, ensure_ascii=False, indent=1))
    return manifest
