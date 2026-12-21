"""Bind model calls to a benchmark run using an append-only ledger boundary."""
from __future__ import annotations

from dataclasses import dataclass
import hashlib
import json
import os
from pathlib import Path
from typing import Any


@dataclass(frozen=True)
class LedgerMarker:
    path: Path
    offset: int = 0
    device: int | None = None
    inode: int | None = None
    prefix_sha256: str | None = None
    unavailable: str | None = None


def capture_marker(path: Path | str) -> LedgerMarker:
    """Snapshot the ledger before execution; never interrupt a run for capture."""
    path = Path(path)
    try:
        if not path.exists():
            return LedgerMarker(path)
        with path.open('rb') as stream:
            stat = os.fstat(stream.fileno())
            prefix = stream.read(stat.st_size)
        if len(prefix) != stat.st_size or (prefix and not prefix.endswith(b'\n')):
            return LedgerMarker(path, unavailable='incomplete_ledger_boundary')
        return LedgerMarker(path, len(prefix), stat.st_dev, stat.st_ino,
                            hashlib.sha256(prefix).hexdigest())
    except OSError:
        return LedgerMarker(path, unavailable='ledger_unreadable')


def build_index(report: dict[str, Any], report_path: Path | str,
                scenario_path: Path | str, marker: LedgerMarker | None,
                *, deployment: str = 'host') -> dict[str, Any]:
    """Return exact call identities, or an explicit unavailable index.

    IDs are taken from calls that both start and finish within the ledger window
    and belong to Sessions in the saved report. Wall-clock timestamps are not
    used, since benchmark devices can run on a simulated clock.
    """
    report_path, scenario_path = Path(report_path), Path(scenario_path)
    agent = report.get('agent')
    session_ids = agent.get('session_ids', []) if isinstance(agent, dict) else []
    index: dict[str, Any] = {
        'protocol': 'osnative.training_index.v1', 'status': 'unavailable',
        'run_id': report.get('run_id'), 'scenario_id': report.get('scenario_id'),
        'report_sha256': hashlib.sha256(report_path.read_bytes()).hexdigest(),
        'scenario_sha256': hashlib.sha256(scenario_path.read_bytes()).hexdigest(),
        'session_ids': session_ids, 'calls': [],
    }

    def unavailable(reason: str) -> dict[str, Any]:
        index['reason'] = reason
        return index

    if deployment != 'host':
        return unavailable('remote_ledger_boundary_unavailable')
    if marker is None or marker.unavailable:
        return unavailable(marker.unavailable if marker else 'ledger_boundary_unavailable')
    if not isinstance(session_ids, list) or not session_ids or not all(
            isinstance(value, str) and value for value in session_ids):
        return unavailable('report_session_ids_unavailable')
    if len(set(session_ids)) != len(session_ids):
        return unavailable('duplicate_report_session_ids')
    try:
        with marker.path.open('rb') as stream:
            stat = os.fstat(stream.fileno())
            if marker.inode is not None and (stat.st_dev, stat.st_ino) != (marker.device, marker.inode):
                return unavailable('ledger_replaced')
            if stat.st_size < marker.offset:
                return unavailable('ledger_truncated')
            prefix = stream.read(marker.offset)
            if marker.prefix_sha256 is not None and hashlib.sha256(prefix).hexdigest() != marker.prefix_sha256:
                return unavailable('ledger_prefix_changed')
            window = stream.read(stat.st_size - marker.offset)
        if not window or not window.endswith(b'\n'):
            return unavailable('incomplete_ledger_window')
        if len(window) != stat.st_size - marker.offset:
            return unavailable('ledger_changed_during_read')
        rows = [json.loads(line) for line in window.splitlines() if line.strip()]
        if not all(isinstance(row, dict) and row.get('protocol') == 'osnative.model_accounting.v1'
                   for row in rows):
            return unavailable('invalid_ledger_window')
    except (OSError, ValueError, UnicodeError):
        return unavailable('ledger_unreadable_or_invalid')

    sessions = set(session_ids)
    started: dict[str, dict[str, Any]] = {}
    finished: set[str] = set()
    for row in rows:
        if row.get('component') != 'agent':
            continue
        if not isinstance(row.get('session_id'), str):
            return unavailable('invalid_call_identity')
        if row['session_id'] not in sessions:
            continue
        event = row.get('event')
        if not isinstance(event, str):
            return unavailable('invalid_ledger_window')
        if event not in {'model_call_started', 'model_call_finished'}:
            continue
        call_id = row.get('call_id')
        if not isinstance(call_id, str) or not call_id:
            return unavailable('invalid_call_identity')
        if event == 'model_call_started':
            if call_id in started or call_id in finished:
                return unavailable('duplicate_call_identity')
            started[call_id] = row
        else:
            if call_id not in started or call_id in finished:
                return unavailable('call_outside_execution_boundary')
            if row.get('session_id') != started[call_id]['session_id']:
                return unavailable('inconsistent_call_identity')
            finished.add(call_id)
    if not started:
        return unavailable('no_agent_calls_observed')
    if set(started) != finished:
        return unavailable('incomplete_agent_calls')
    index.update({
        'status': 'complete',
        'calls': [{'call_id': call_id, 'session_id': row['session_id'], 'component': 'agent'}
                  for call_id, row in started.items()],
        'ledger_window': {'start_offset': marker.offset, 'end_offset': stat.st_size,
                          'sha256': hashlib.sha256(window).hexdigest()},
    })
    return index
