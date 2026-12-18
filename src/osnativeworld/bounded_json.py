"""Read large immutable evidence without expanding repeated diagnostic trees.

Only containers below a ``gaps`` key share storage. Their JSON value, ordering,
multiplicity and canonical digest remain unchanged. Treat loaded diagnostics as
read-only; ordinary business data retains independent mutable containers.
"""
from decimal import Decimal
import hashlib
import json
from pathlib import Path


def file_sha256(path):
    digest = hashlib.sha256()
    with Path(path).open('rb') as stream:
        for block in iter(lambda: stream.read(8 * 1024 * 1024), b''):
            digest.update(block)
    return digest.hexdigest()


def _unique(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError('Duplicate JSON key: ' + key)
        result[key] = value
    return result


def load_json(path, *, streaming_threshold=64 * 1024 * 1024):
    path = Path(path)
    if path.stat().st_size < streaming_threshold:
        return json.loads(path.read_text(encoding='utf-8'), object_pairs_hook=_unique)
    try:
        import ijson
    except ImportError as error:
        raise RuntimeError('Large evidence requires the evidence-archives extra (ijson).') from error

    stack, pool = [], {}
    root = None

    def token(value):
        return (type(value), id(value) if isinstance(value, (dict, list)) else value)

    with path.open('rb') as stream:
        for event, value in ijson.basic_parse(stream):
            if event in ('start_map', 'start_array'):
                shared = bool(stack and (stack[-1][2] or stack[-1][1] == 'gaps'))
                stack.append([{} if event == 'start_map' else [], None, shared])
                continue
            if event == 'map_key':
                if value in stack[-1][0]:
                    raise ValueError('Duplicate JSON key: ' + value)
                stack[-1][1] = value
                continue
            if event in ('end_map', 'end_array'):
                value, _, shared = stack.pop()
                if shared:
                    key = ((dict, tuple((k, token(v)) for k, v in value.items()))
                           if isinstance(value, dict) else (list, tuple(map(token, value))))
                    value = pool.setdefault(key, value)
            elif isinstance(value, Decimal):
                value = float(value)
            if stack:
                parent, key, _ = stack[-1]
                if isinstance(parent, dict):
                    parent[key] = value
                    stack[-1][1] = None
                else:
                    parent.append(value)
            else:
                root = value
    return root
