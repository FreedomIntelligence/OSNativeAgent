"""Bind a scheduled change to an object really created earlier in this run."""

from collections.abc import Mapping
from .dynamic_world import StatePredicate, _resolve_path


def resolve_reference(reference, snapshot, previous=None):
    if set(reference) != {'$runtime_ref', 'path', 'identity_field', 'where'}:
        raise ValueError('runtime reference requires an identity and a row selector')
    if reference['path'] != 'apps.mdidi.user_orders' or reference['identity_field'] != 'id':
        raise ValueError('runtime references currently support real DiDi user orders only')
    clauses = [StatePredicate.from_mapping(x, 'runtime_ref.where') for x in reference['where']]
    if not clauses:
        raise ValueError('runtime reference cannot select all historical objects')
    rows = _resolve_path(snapshot, reference['path'])
    if not isinstance(rows, list):
        raise ValueError('runtime reference canonical source is unavailable')
    if isinstance(previous, Mapping) and previous.get('available') is False:
        return None, {**previous, 'reason': 'upstream_dependency_already_unmet'}
    selected = [row for row in rows if all(clause.evaluate(row)[0] for clause in clauses)]
    result = {'available': False, 'reason': 'upstream_order_missing', 'matched_count': len(selected)}
    if len(selected) != 1:
        result['reason'] = 'upstream_order_missing' if not selected else 'upstream_order_ambiguous'
        return None, result
    if selected[0].get('status') in {'已取消', '已完成'}:
        return None, {**result, 'reason': 'upstream_order_already_closed'}
    identity = selected[0].get(reference['identity_field'])
    if identity is None:
        raise ValueError('runtime reference row has no identity')
    if isinstance(previous, Mapping) and previous.get('identity') not in (None, identity):
        return None, {**result, 'reason': 'upstream_object_replaced', 'original_identity': previous['identity']}
    return identity, {**result, 'available': True, 'reason': 'bound_real_order', 'identity': identity}
