"""Read-only accounting for shared notification decisions, scoped to this run's Sessions."""
from __future__ import annotations
import json
from pathlib import Path
from typing import Any
from .token_usage import normalized_usage


def notification_resources(path: Path, session_ids: set[str], scanner=None) -> dict[str, Any]:
    rows = []
    malformed = False
    for line in path.read_text().splitlines() if path.exists() else []:
        try:
            row = json.loads(line)
            tasks = row.get('input', {}).get('tasks', [])
            if any(t.get('session_id') in session_ids for t in tasks):
                rows.append(row)
        except (ValueError, AttributeError, TypeError):
            malformed = True
    inputs: set[str] = set()
    outputs: set[str] = set()
    for row in rows:
        if scanner is not None:
            inputs.update(m.field_name for m in scanner.scan(row.get('input'), plane='model_input'))
            outputs.update(m.field_name for m in scanner.scan(row.get('raw_output'), plane='model_output'))
    usage = [normalized_usage(r.get('usage')) for r in rows]
    integer = lambda x: isinstance(x, int) and not isinstance(x, bool) and x >= 0
    values = {key: [u[key] for u in usage] for key in (
        'uncached_input_tokens', 'input_tokens', 'output_tokens',
        'cache_read_tokens', 'cache_write_tokens', 'total_tokens')}
    result: dict[str, Any] = {'source': 'shared_notification_classifier', 'model_calls': len(rows),
        'failed_calls': sum(r.get('error') is not None for r in rows), 'trace_valid': not malformed,
        'input_fields': sorted(inputs), 'output_fields': sorted(outputs)}
    for key, items in values.items():
        result[key] = sum(items) if not malformed and all(integer(v) for v in items) else None
        known = [v for v in items if integer(v)]
        result[key + '_known_sum'] = sum(known) if known or not rows else None
    return result
