"""Normalize reported usage without treating an absent response as zero cost."""
from collections.abc import Mapping


def token_value(value):
    return value if type(value) is int and value >= 0 else None


def normalized_usage(raw):
    """DSH input is uncached; its optional cache buckets default to zero."""
    raw = raw if isinstance(raw, Mapping) else {}
    uncached = token_value(raw.get('inputTokens'))
    output = token_value(raw.get('outputTokens'))
    cache = {}
    for key, field in [('cache_read_tokens', 'cacheReadTokens'), ('cache_write_tokens', 'cacheWriteTokens')]:
        value = raw.get(field)
        cache[key] = 0 if value is None and uncached is not None and output is not None else token_value(value)
    input_tokens = (uncached + sum(cache.values())
                    if uncached is not None and all(v is not None for v in cache.values()) else None)
    return {'uncached_input_tokens': uncached, 'input_tokens': input_tokens,
            'output_tokens': output, **cache,
            'total_tokens': input_tokens + output if input_tokens is not None and output is not None else None}


def session_usage(metrics):
    """Also recover totals from older snapshots with missing optional buckets."""
    raw = metrics.get('token_usage') or {}
    coverage = metrics.get('token_usage_coverage') or {}
    known = coverage.get('known_sums') or {}
    usage = normalized_usage({
        'inputTokens': raw.get('uncached_input_tokens'),
        'outputTokens': raw.get('output_tokens'),
        'cacheReadTokens': raw.get('cache_read_tokens') if raw.get('cache_read_tokens') is not None else known.get('cacheReadTokens'),
        'cacheWriteTokens': raw.get('cache_write_tokens') if raw.get('cache_write_tokens') is not None else known.get('cacheWriteTokens'),
    })
    if token_value(raw.get('input_tokens')) is not None:
        usage['input_tokens'] = raw['input_tokens']
    if token_value(raw.get('total_tokens')) is not None:
        usage['total_tokens'] = raw['total_tokens']
    elif usage['input_tokens'] is not None and usage['output_tokens'] is not None:
        usage['total_tokens'] = usage['input_tokens'] + usage['output_tokens']
    return usage
