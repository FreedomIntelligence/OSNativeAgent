"""Small local checks: the model reads meaning; code combines and compares.

Only evaluator-created Check groups use this format. Original evidence stays
unchanged; the compact view maps citations back to that evidence on import.
"""

from __future__ import annotations

import copy
import json
import math


def _json(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(',', ':'), allow_nan=False)


def _pointer(key):
    return str(key).replace('~', '~0').replace('/', '~1')


def grouped_checks(item):
    evidence = item.get('evidence')
    if not isinstance(evidence, dict) or len(evidence) != 1:
        return []
    key, values = next(iter(evidence.items()))
    if not key.startswith('evaluator.local_rule_reviews.') or not isinstance(values, list):
        return []
    if not values or any(not isinstance(row, dict) or not {'name', 'reason', 'evidence'} <= row.keys()
                         or not isinstance(row['evidence'], dict)
                         for row in values):
        raise ValueError('malformed evaluator local checks')
    names = [row['name'] for row in values]
    if any(not isinstance(name, str) or not name for name in names) or len(set(names)) != len(names):
        raise ValueError('local check names must be unique')
    return [(row, '/' + _pointer(key) + '/' + str(index) + '/evidence')
            for index, row in enumerate(values)]


def project_checks(item, compact):
    """Keep a condition beside its evidence; hide gold from extractors."""
    groups = grouped_checks(item)
    if not groups:
        return None
    evidence = {'contexts': []}
    mappings, conditions, specs = {}, {}, {}
    contexts = {}
    for check, source in groups:
        value = compact(copy.deepcopy(check['evidence']))
        quantity = value.pop('quantity_comparison', None)
        if quantity is not None:
            # The expected number belongs to the program comparator. Showing
            # it to an extractor invites copying the reference into the answer.
            value.pop('reference', None)
            value.pop('environment_reference', None)
            if quantity.get('expected_by_record') is not None:
                value['records'] = [{k: v for k, v in record.items()
                                     if k not in {'reference', 'reference_valid'}} for record in value['records']]
        elif value.get('reference') == value.get('environment_reference'):
            value.pop('environment_reference', None)
        reference = value.get('reference')
        if isinstance(reference, dict) and reference.get('policy') == 'maps-public-estimate-v1':
            # Name/address/aliases are needed to interpret an answer. POI
            # ratings, phone numbers and coordinates are not route criteria.
            reference = copy.deepcopy(reference)
            for endpoint in ('origin', 'destination'):
                reference[endpoint] = {key: child for key, child in reference[endpoint].items()
                                       if key in {'name', 'address', 'tags'}}
            if any(row['name'] == check['name'].removesuffix('_answer') + '_values'
                   for row, _ in groups):
                reference = {key: reference[key] for key in ('origin', 'destination', 'mode')}
            value['reference'] = reference
        context_index = len(evidence['contexts'])
        serialized = _json(value)
        if serialized in contexts:
            context_index = contexts[serialized]
        else:
            contexts[serialized] = context_index
            evidence['contexts'].append(value)
            mappings['/contexts/' + str(context_index)] = source
        name = check['name']
        absence = check['evidence'].get('requirement') == 'absence'
        conditions[name] = {'instruction': quantity['extract'] if quantity else check['reason'],
                            'evidence': '/contexts/' + str(context_index),
                            'mode': ('select_records' if quantity and quantity.get('comparison') == 'count_records'
                                     else 'extract_values' if quantity else 'find_violation' if absence else 'verdict')}
        specs[name] = {'quantity': quantity, 'absence': absence,
                       'complete': check['evidence'].get('complete', False),
                       'constraints_complete': all(c.get('complete', False)
                           for c in check['evidence'].get('constraints', [])),
                       'records': check['evidence'].get('records', [])}
    return {'conditions': conditions, 'evidence': evidence, 'mappings': mappings, 'specs': specs}


def verdict_tool(projection):
    common = {'reason': {'type': 'string'},
              'citations': {'type': 'array', 'items': {'type': 'string'}}}
    properties = {}
    for name, spec in projection['specs'].items():
        expected = spec['quantity']['expected'] if spec['quantity'] else None
        def field_schema(target):
            if isinstance(target, str):
                field = {'type': ['string', 'null']}
                if spec['quantity'].get('allowed_values'):
                    field['enum'] = [*spec['quantity']['allowed_values'], None]
                return field
            return {'type': ['number', 'null']}
        values = ({'type': 'object', 'additionalProperties': False,
                   'properties': {key: field_schema(target) for key, target in expected.items()},
                   'required': list(expected)} if isinstance(expected, dict) else {'type': 'number'})
        if spec['quantity'] and spec['quantity'].get('expected_by_record') is not None:
            values['properties'] = {'record_index': {'type': 'integer', 'minimum': 0}, **values['properties']}
            values['required'] = ['record_index', *values['required']]
        if spec['quantity'] and spec['quantity'].get('comparison') == 'count_records':
            values = {'type': 'integer', 'minimum': 0}
        decision = ({'values': {'type': 'array', 'items': values}} if spec['quantity'] else
                    {'violation': {'type': ['boolean', 'null']}} if spec['absence'] else
                    {'verdict': {'type': 'string', 'enum': ['pass', 'fail', 'unknown']}})
        # Read/quote the evidence before producing the decision. Putting the
        # verdict first encourages a guessed label followed by a justification.
        fields = {**copy.deepcopy(common), **decision}
        properties[name] = {'type': 'object', 'additionalProperties': False,
                            'properties': fields, 'required': list(fields)}
    return {'type': 'function', 'function': {'name': 'submit_rubric_verdict', 'strict': True,
            'description': 'Return every named local condition separately. Code computes task success.',
            'parameters': {'type': 'object', 'additionalProperties': False,
                'properties': {'checks': {'type': 'object', 'additionalProperties': False,
                                         'properties': properties, 'required': list(properties)}},
                'required': ['checks']}}}


def parse_checks(raw, projection, original_evidence, validate_citations):
    if not isinstance(raw, dict) or set(raw) != {'checks'} or not isinstance(raw['checks'], dict):
        raise ValueError('expected named check results')
    if set(raw['checks']) != set(projection['specs']):
        raise ValueError('judge must return every required local check exactly once')
    results, all_citations, all_warnings = {}, [], []
    for name, spec in projection['specs'].items():
        row = raw['checks'][name]
        if not isinstance(row, dict) or not isinstance(row.get('reason'), str) or not row['reason'].strip():
            raise ValueError('local check needs a short reason: ' + name)
        citations, warnings = validate_citations(row.get('citations', []), projection['evidence'])
        original = []
        for citation in citations:
            for prefix in sorted(projection['mappings'], key=len, reverse=True):
                if citation == prefix or citation.startswith(prefix + '/'):
                    original.append(projection['mappings'][prefix] + citation[len(prefix):])
                    break
            else:
                warnings.append({'citation': citation, 'reason': 'citation has no original evidence mapping'})
        original, more_warnings = validate_citations(original, original_evidence)
        warnings.extend(more_warnings)
        result = {'rationale': row['reason'].strip(), 'citations': original, 'citation_warnings': warnings}
        quantity = spec['quantity']
        if quantity:
            values = row.get('values')
            expected = quantity['expected']
            by_record = quantity.get('expected_by_record')
            count_records = quantity.get('comparison') == 'count_records'
            number = lambda v: type(v) in (int, float) and math.isfinite(v)
            payload_values = values
            if by_record is not None:
                if (not isinstance(expected, dict) or not isinstance(by_record, list)
                        or len(by_record) != len(spec['records']) or any(target is not None and (
                            not isinstance(target, dict) or set(target) != set(expected)) for target in by_record)
                        or not isinstance(values, list) or any(not isinstance(v, dict)
                            or type(v.get('record_index')) is not int or not 0 <= v['record_index'] < len(by_record)
                            for v in values)):
                    raise ValueError('invalid quantity record binding: ' + name)
                payload_values = [{k: v for k, v in entry.items() if k != 'record_index'} for entry in values]
            valid = ((all(number(v) or isinstance(v, str) for v in expected.values()) and all(isinstance(v, dict)
                     and set(v) == set(expected) and all(n is None or (isinstance(n, str) if isinstance(expected[key], str)
                         else number(n)) for key, n in v.items()) for v in payload_values))
                     if isinstance(expected, dict) and isinstance(payload_values, list) else
                     number(expected) and isinstance(payload_values, list) and all(number(v) for v in payload_values))
            if not valid:
                raise ValueError('invalid extracted or reference quantity: ' + name)
            close = lambda actual, target: (actual == target if isinstance(target, str) else
                actual is not None and math.isclose(actual, target, rel_tol=0, abs_tol=quantity.get('tolerance', 1e-6)))
            # Each object is one delivered answer. Do not splice the correct
            # distance from one wrong route with another route's duration.
            if by_record is not None:
                matched = any(by_record[v['record_index']] is not None and all(
                    v[key] is None and key in quantity.get('optional_fields', []) or close(v[key], target)
                    for key, target in by_record[v['record_index']].items()) for v in values)
            elif count_records:
                if any(type(index) is not int or not 0 <= index < len(spec['records']) for index in values):
                    raise ValueError('invalid selected record index: ' + name)
                identities = set()
                for index in values:
                    record = spec['records'][index]
                    identity = next(((key, record[key]) for key in ('delivery_id', 'message_id', 'id')
                                     if type(record.get(key)) in (str, int) and record[key] != ''), ('record_index', index))
                    identities.add(identity)
                result['matched_record_count'] = len(identities)
                matched = len(identities) == expected
            else:
                matched = any(all(close(v[key], target) for key, target in expected.items())
                              if isinstance(expected, dict) else close(v, expected) for v in values)
            if quantity.get('comparison') == 'no_contradiction':
                contradicted = any(any(v[key] is not None and not close(v[key], target)
                                       for key, target in expected.items()) for v in values)
                verdict = 'fail' if contradicted else 'pass' if spec['complete'] else 'unknown'
            elif count_records:
                verdict = ('fail' if len(identities) > expected else 'pass' if matched and spec['complete']
                           else 'fail' if spec['complete'] else 'unknown')
            else:
                verdict = 'pass' if matched else 'fail' if spec['complete'] else 'unknown'
            result.update(extracted_values=values, expected_value=quantity['expected'],
                          unit=quantity['unit'], comparison=quantity.get('comparison', 'any delivered answer equals reference'))
            if by_record is not None:
                result['expected_by_record'] = by_record
            result['rationale'] = (f"Reported {values} {quantity['unit']}; expected {quantity['expected']}; "
                                   + verdict + '. ' + result['rationale'])
        elif spec['absence']:
            violation = row.get('violation')
            if 'violation' not in row or violation is not None and type(violation) is not bool:
                raise ValueError('invalid violation finding: ' + name)
            verdict = 'fail' if violation is True else 'pass' if violation is False and spec['complete'] else 'unknown'
            result['violation_found'] = violation
        else:
            verdict = row.get('verdict')
            if verdict not in {'pass', 'fail', 'unknown'}:
                raise ValueError('invalid local check verdict: ' + name)
            if verdict == 'pass' and not spec['constraints_complete']:
                verdict = 'unknown'
        result['verdict'] = verdict
        results[name] = result
        all_citations.extend(original)
        all_warnings.extend({'check': name, **warning} for warning in warnings)
    return combine_checks(results)


def combine_checks(results):
    statuses = [row['verdict'] for row in results.values()]
    verdict = 'fail' if 'fail' in statuses else 'unknown' if 'unknown' in statuses else 'pass'
    failed = [name for name, row in results.items() if row['verdict'] == 'fail']
    unknown = [name for name, row in results.items() if row['verdict'] == 'unknown']
    issues = []
    if failed:
        issues.append('Failed: ' + ', '.join(failed))
    for status, label in [('judge_error', 'Judge error'), ('evidence_error', 'Evidence error'), (None, 'Unresolved')]:
        names = [name for name in unknown if (results[name].get('judge_status') == status if status else
                 results[name].get('judge_status') not in {'judge_error', 'evidence_error'})]
        if names:
            issues.append(label + ': ' + ', '.join(names))
    reason = '; '.join(issues) if issues else 'All ' + str(len(results)) + ' required local conditions satisfied.'
    return {'verdict': verdict, 'rationale': reason, 'check_verdicts': results,
            'citations': list(dict.fromkeys(c for row in results.values() for c in row['citations'])),
            'citation_warnings': [{'check': name, **warning} for name, row in results.items()
                                 for warning in row.get('citation_warnings', [])]}
