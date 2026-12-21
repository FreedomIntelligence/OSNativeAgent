"""Provider accounting evidence. Missing fields remain unknown, never zero-filled."""
from __future__ import annotations

import json
from pathlib import Path
from typing import Any, Mapping


def token_evidence(payload: Mapping[str, Any] | None) -> dict[str, Any]:
    raw = payload.get('usage') if isinstance(payload, Mapping) else None
    raw = raw if isinstance(raw, Mapping) else {}
    def value(*keys):
        return next((raw[k] for k in keys if type(raw.get(k)) is int and raw[k] >= 0), None)
    known = {'input_tokens': value('prompt_tokens', 'input_tokens'),
             'output_tokens': value('completion_tokens', 'output_tokens'),
             'total_tokens': value('total_tokens')}
    issues = [f'missing_{key}' for key, number in known.items() if number is None]
    if all(number is not None for number in known.values()) and known['total_tokens'] != known['input_tokens'] + known['output_tokens']:
        issues.append('inconsistent_total')
    choices = payload.get('choices', []) if isinstance(payload, Mapping) else []
    visible = any(isinstance(row, Mapping) and isinstance(row.get('message'), Mapping)
                  and any(row['message'].get(key) for key in ('content', 'tool_calls', 'function_call')) for row in choices)
    if visible and known['output_tokens'] == 0:
        issues.append('nonempty_response_with_zero_output_tokens')
    return {'complete': not issues, 'known_values': known, 'issues': issues,
            'semantics': 'provider_reported_input_includes_cache; no missing-token imputation'}


def jsonl_attempt_recorder(path: Path, component: str):
    def record(event: Mapping[str, Any]) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        with path.open('a', encoding='utf-8') as handle:
            path.chmod(0o600)
            handle.write(json.dumps({'component': component, **event}, ensure_ascii=False, sort_keys=True) + '\n')
    return record
