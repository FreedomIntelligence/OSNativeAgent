"""Count the captured request ledger, including retries and auxiliary models.

The per-device index spans earlier scenes, and its device timestamps can rewind.
Use journal order and the capture's Session identities, never timestamp ranges.
"""
from collections import defaultdict
import json

from .benchmark.token_usage import normalized_usage, token_value


FIELDS = ('calls', 'failed_calls', 'usage_reported_calls', 'usage_unknown_calls',
          'input_tokens_known', 'output_tokens_known', 'tokens_known')


def read_request_ledger(path, sessions):
    """Recover a valid appended record after historical crash zero padding.

    Preserve the file. A damaged prefix within this capture remains an error;
    only padding before its first recorded call (or after its boundary) can be
    excluded. Other malformed bytes are never silently discarded.
    """
    rows, repairs = [], []
    with path.open('rb') as stream:
        for number, raw in enumerate(stream, 1):
            if not raw.strip():
                continue
            clean = raw.lstrip(b'\0')
            padding = len(raw) - len(clean)
            if padding:
                repairs.append({'line': number, 'row_index': len(rows), 'zero_bytes': padding})
            if clean.strip():
                rows.append(json.loads(clean))
    start = next((i for i, row in enumerate(rows) if row.get('session_id') in sessions), None)
    if start is None:
        raise ValueError('Request index does not contain the captured Sessions')
    end = next((i for i in range(start, len(rows)) if rows[i].get('session_id')
                and rows[i]['session_id'] not in sessions), len(rows))
    for repair in repairs:
        index = repair['row_index']
        if (start < index < end
                or (index == start and rows[start].get('event') != 'model_call_started')
                or (end == len(rows) and index >= end)):
            raise ValueError('Request index has damaged bytes inside captured Sessions')
    return rows, start, end, repairs


def captured_request_costs(report_path, report, inputs=None):
    path = report_path.parent / 'runs/_requests/model-http.jsonl'
    if not path.is_file():
        return None
    if inputs is not None:
        inputs.add(path)
    sessions = set(report.get('agent', {}).get('session_ids', []))
    rows, start, end, repairs = read_request_ledger(path, sessions)
    # A portable capture normally ends at this scene. Also tolerate an appended
    # index, but never charge the next scene's requests to this one.
    prior = {row.get('call_id') for row in rows[:start]}
    calls = defaultdict(list)
    for row in rows[start:end]:
        call = row.get('call_id')
        if isinstance(call, str) and call and call not in prior:
            calls[call].append(row)
    components = {}
    partial = http_attempts = 0
    complete_successes = defaultdict(int)
    buckets = defaultdict(lambda: defaultdict(int))
    for events in calls.values():
        starts = [r for r in events if r.get('event') == 'model_call_started']
        finishes = [r for r in events if r.get('event') == 'model_call_finished']
        if not starts:
            raise ValueError('Request index contains an unanchored call')
        if len({json.dumps(r, sort_keys=True) for r in finishes}) > 1:
            raise ValueError('Request index contains conflicting call completions')
        names = {r.get('component') or 'unknown' for r in events}
        if len(names) != 1:
            raise ValueError('Request index changes a call component')
        name = names.pop()
        name = 'main_agent' if name == 'agent' else name
        counts = components.setdefault(name, dict.fromkeys(FIELDS, 0))
        counts['calls'] += 1
        finish = finishes[-1] if finishes else {}
        kind = (finish.get('finish') or {}).get('kind')
        unsuccessful = kind in (None, 'error', 'aborted')
        counts['failed_calls'] += unsuccessful
        # Adapter-generated zero counters on errors are not evidence of free
        # requests. Positive partial counters are a lower bound, still unknown.
        usage = normalized_usage(finish.get('usage'))
        complete = ((finish.get('usage_evidence') or {}).get('complete') is True
                    and usage['total_tokens'] is not None)
        counts['usage_reported_calls'] += complete
        counts['usage_unknown_calls'] += not complete
        if complete and not unsuccessful:
            complete_successes[name] += 1
        raw = finish.get('usage') or {}
        known = {key: token_value(raw.get(key)) or 0 for key in
                 ('inputTokens', 'cacheReadTokens', 'cacheWriteTokens', 'outputTokens')}
        if complete or sum(known.values()) > 0:
            input_known = known['inputTokens'] + known['cacheReadTokens'] + known['cacheWriteTokens']
            counts['input_tokens_known'] += input_known
            counts['output_tokens_known'] += known['outputTokens']
            counts['tokens_known'] += input_known + known['outputTokens']
            for key, value in known.items():
                buckets[name][key] += value
            partial += not complete
        http_attempts += len({r.get('attempt_id') for r in events
                              if r.get('event') == 'http_started' and r.get('attempt_id')})
    totals = {field: sum(c[field] for c in components.values()) for field in FIELDS}
    totals['tokens'] = totals['tokens_known'] if totals['usage_unknown_calls'] == 0 else None
    return totals, components, {
        'source': 'captured_request_ledger', 'path': str(path),
        'scope': 'Agent, routing, notification triage, memory, compaction and other runtime model calls; excludes benchmark user and judge models.',
        'http_attempts': http_attempts, 'partial_usage_calls': partial,
        'reported_token_buckets_known': dict(buckets),
        'complete_successes': dict(complete_successes),
        'boundary': 'First captured Session through capture end, stopping before a foreign Session; journal order, not device timestamps.',
        **({'historical_zero_padding_recovery': repairs,
            'historical_gap_note': 'Zero bytes outside the selected capture retained in the raw journal. Historical missing requests/cost remain unknown; never inferred as zero.'} if repairs else {}),
    }
