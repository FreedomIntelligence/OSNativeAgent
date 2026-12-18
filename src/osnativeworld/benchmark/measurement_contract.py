"""Declarative task measurement admission and serialized evidence validation.

No model calls, device queries, score changes or inferred business records.
The same declared fields are checked at registration, RESET and export.
"""
from __future__ import annotations
import copy
import hashlib
import json
from pathlib import Path

BASE = Path(__file__).resolve().parent
CAPABILITIES = BASE / 'measurement_capabilities.json'
from .bundle import SUITE, load_json
PROTOCOL = 'osnativeworld.task_measurement.v1'
TYPES = {'json':object, 'object':dict, 'array':list, 'integer':int, 'boolean':bool, 'string':str}

class MeasurementContractError(RuntimeError):
    pass

def read(path):
    return load_json(path)

def digest(value):
    return hashlib.sha256(json.dumps(value,sort_keys=True,separators=(',',':'),ensure_ascii=False).encode()).hexdigest()

def predicate_paths(value, parent=''):
    """Read dependencies come from the actual executable predicate, including row filters."""
    if isinstance(value, list):
        for item in value:
            yield from predicate_paths(item, parent)
    elif isinstance(value, dict):
        path = value.get('path') if 'op' in value else None
        current = parent
        if isinstance(path, str):
            current = path if path.startswith(('apps.', 'system.', 'media.', 'evaluator')) else (parent + '.' + path if parent else path)
            if current.startswith(('apps.', 'system.', 'media.')):
                yield current
        for key, child in value.items():
            context = current + '.*' if key == 'where' and current else current
            yield from predicate_paths(child, context)


def compile_task(card, raw, capabilities=None):
    """Compile generator-declared App dependencies into explicit field paths."""
    cap = capabilities or read(CAPABILITIES)
    fields = {f['path']:copy.deepcopy(f) for f in cap['apps']['os'] if f['path'].startswith('system.time.')}
    if not card.get('app_bindings'):
        raise MeasurementContractError('Task has no declared measurement owners: '+card['task_id'])
    owners = {b['app_id'] for b in card['app_bindings']}
    alias = card.get('lineage', {}).get('rule_alias')
    if alias:
        if alias not in cap['rule_alias_owners']:
            raise MeasurementContractError('Undeclared procedural rule dependencies: '+alias)
        owners.update(cap['rule_alias_owners'][alias])
    def check_dependencies(value):
        if isinstance(value,dict):
            for key,registry in [('kind','business_check_owners'),('reference_kind','reference_owners')]:
                if key in value:
                    if value[key] not in cap[registry]:
                        raise MeasurementContractError('Undeclared verifier dependencies: '+str(value[key]))
                    owners.update(cap[registry][value[key]])
            for child in value.values():check_dependencies(child)
        elif isinstance(value,list):
            for child in value:check_dependencies(child)
    check_dependencies(card.get('business_checks',{}))
    # Declarative scoring paths are validated directly from the task; there is
    # no separately maintained list for these predicates.
    from .measurement_access import FieldReader
    all_fields = [field for entries in cap['apps'].values() for field in entries]
    reader = FieldReader(all_fields)
    task = next(t for t in raw['tasks'] if t['task_id'] == card['task_id'])
    dependencies = sorted(set(predicate_paths(task)))
    for path in dependencies:
        node, normalized, _ = reader.node(path.split('.'))
        if node is None:
            raise MeasurementContractError('Scoring predicate has no capture declaration: ' + path)
        for app, declarations in cap['apps'].items():
            if any(normalized == f['path'] or normalized.startswith(f['path'] + '.') for f in declarations):
                owners.add(app)
    for app in sorted(owners):
        if app not in cap['apps']:
            raise MeasurementContractError('No measurement capability for App '+app)
        for field in cap['apps'][app]:
            if field.get('optional') and not field.get('optional_reason'):
                raise MeasurementContractError('Optional field needs an explicit source/compatibility reason')
            if field['type'] not in TYPES and field['type'] != 'nullable_object':
                raise MeasurementContractError('Unsupported measurement type')
            if field['path'] in fields and fields[field['path']] != field:
                raise MeasurementContractError('Conflicting measurement field '+field['path'])
            fields[field['path']] = copy.deepcopy(field)
    # Every task retains explicit windows even when its evaluator is procedural.
    ids = [n['id'] for n in raw['timeline']]
    task = next(t for t in raw['tasks'] if t['task_id']==card['task_id'])
    stages = {task['establishment_node']} | {m['stage'] for m in task['milestones']}
    stages.update(m['stage'] for m in task.get('minefields',[]) if 'stage' in m)
    if not stages <= set(ids):
        raise MeasurementContractError('Unknown task measurement stage')
    return {'protocol':PROTOCOL,'task_id':card['task_id'],'capabilities_sha256':digest(cap),
            'fields':sorted(fields.values(),key=lambda f:f['path']), 'owners':sorted(owners),
            'required_stages':[n for n in ids if n in stages], 'predicate_reads':dependencies,
            'initial_clock':True,'public_delivery_ledger':True,
            'empty_collections_are_valid':True}

def validate_entry(entry, raw, capabilities=None):
    cap = capabilities or read(CAPABILITIES)
    if {t['task_id'] for t in entry['tasks']} != {t['task_id'] for t in raw['tasks']}:
        raise MeasurementContractError('Measurement task membership mismatch')
    for card in entry['tasks']:
        compile_task(card,raw,cap)
    return {'verified':True,'tasks':len(entry['tasks']),'capabilities_sha256':digest(cap)}

def for_scenario(scenario, suite_path=SUITE):
    suite=read(suite_path)
    entry=next((e for e in suite['scenarios'] if e['id']==scenario.scenario_id),None)
    if entry is None:
        if scenario.scenario_id.endswith('_benchmark_v4'):
            raise MeasurementContractError('Unregistered V4 measurement contract')
        return None  # Explicit legacy route, not a new-suite admission.
    root=BASE.parents[2]
    raw=read(root/entry['path'])
    validate_entry(entry,raw)
    if {t.task_id for t in scenario.tasks}!={t['task_id'] for t in raw['tasks']}:
        raise MeasurementContractError('Runtime task membership differs from contract')
    if [(n.node_id,n.at_ms) for n in scenario.timeline] != [(n['id'],_at(n['at'])) for n in raw['timeline']]:
        raise MeasurementContractError('Runtime windows differ from registered measurement')
    contracts = [compile_task(c, raw) for c in entry['tasks']]
    fields={f['path']:f for c in contracts for f in c['fields']}
    return {'scenario_id':scenario.scenario_id,'fields':list(fields.values()),
            'apps':sorted({app for c in contracts for app in c['owners']}),
            'task_contracts':contracts,
            'stages':{n.node_id:n.at_ms for n in scenario.timeline},
            'source_sha256':digest(entry),'initial_ms':scenario.start_at_ms}

def _at(value):
    from datetime import datetime
    return int(datetime.fromisoformat(value).timestamp()*1000)


def for_saved_task_scope(scenario, task_ids, suite_path=SUITE):
    """Offline task admission; never substitutes for full run/RESET admission.

    Require all result stages and explicitly registered business references and
    window boundaries. This permits later, complete tasks in historical exports
    without inventing an unrelated first-turn clock. Undeclared legacy procedural
    windows are deliberately unsupported, rather than guessed.
    """
    contract = for_scenario(scenario, suite_path)
    selected = set(task_ids)
    entry = next(e for e in read(suite_path)['scenarios'] if e['id'] == scenario.scenario_id)
    cards = {t['task_id']: t for t in entry['tasks']}
    current = {t['task_id']: t for t in contract['task_contracts']}
    if not selected or not selected <= cards.keys():
        raise MeasurementContractError('Unknown/empty saved task scope')
    stages = {scenario.timeline[-1].node_id}
    def dependencies(value):
        if isinstance(value, dict):
            for key, child in value.items():
                if key in {'after', 'before', 'reference_stage', 'baseline', 'established', 'committed_stage'}:
                    if not isinstance(child, str) or child not in contract['stages']:
                        raise MeasurementContractError('Unknown saved task stage dependency: ' + str(child))
                    stages.add(child)
                else:
                    dependencies(child)
        elif isinstance(value, list):
            for child in value:
                dependencies(child)
    for tid in selected:
        card = cards[tid]
        if card.get('lineage', {}).get('rule_alias'):
            raise MeasurementContractError('Legacy procedural task needs explicit stage dependencies')
        stages.update(current[tid]['required_stages'])
        dependencies(card['business_checks'])
    return {**contract, 'scope': 'saved_tasks_only', 'selected_tasks': sorted(selected),
            'full_run_admission': False,
            'stages': {s: at for s, at in contract['stages'].items() if s in stages},
            'initial_ms': min(contract['stages'][s] for s in stages)}

def _check_path(value, parts, kind, prefix='', *, optional=False):
    if not parts:
        valid=True if kind=='json' else (value is None or type(value) is dict) if kind=='nullable_object' else type(value) is TYPES[kind]
        return [] if valid else [prefix+': wrong type '+type(value).__name__]
    name,*rest=parts
    if name=='*':
        if not isinstance(value,(dict,list)):
            return [prefix+': wildcard parent is not a collection']
        children=value.values() if isinstance(value,dict) else value
        return [err for child in children for err in _check_path(child,rest,kind,prefix+'.*', optional=optional)]
    if not isinstance(value,dict) or name not in value:
        return [] if optional else [prefix+'.'+name+': missing']
    return _check_path(value[name],rest,kind,(prefix+'.'+name).lstrip('.'), optional=optional)

def inspect_snapshot(contract, snapshot, *, at_ms=None, delivery=False):
    errors=[]; coverage_gaps=[]
    for spec in contract['fields']:
        if spec.get('when_record_present'):
            parent = snapshot
            for part in spec['when_record_present'].split('.'):
                parent = parent.get(part) if isinstance(parent,dict) else None
            if parent is None or parent == {}:
                continue  # The separately declared nullable parent is still checked.
        errors.extend(_check_path(snapshot,spec['path'].split('.'),spec['type'],optional=spec.get('optional',False)))
    clock=snapshot.get('evaluator',{}).get('execution_clock',{}).get('boundaries',{})
    for required in {contract['initial_ms'],at_ms} - {None}:
        observed=clock.get(str(required))
        if type(observed) is not int or observed < required:
            errors.append('evaluator.execution_clock.boundaries.'+str(required)+': missing/invalid actual time')
    if delivery:
        from .user_channel_evidence import inspect_delivery_clock, is_environment_capture
        modern = is_environment_capture(snapshot.get('evaluator', {}))
        for path,kind in [('evaluator.user_channel.messages','array'),('evaluator.user_channel.capture_complete','boolean')]:
            errors.extend(_check_path(snapshot,path.split('.'),kind))
        if snapshot.get('evaluator',{}).get('user_channel',{}).get('capture_complete') is not True:
            (coverage_gaps if modern else errors).append('Public user delivery capture incomplete')
        delivery_clock = inspect_delivery_clock(snapshot.get('evaluator', {}))
        errors.extend(delivery_clock['errors'])
        from .user_channel_evidence import ENVIRONMENT_CAPTURE_PROTOCOL
        capture = snapshot.get('evaluator', {}).get('environment_capture', {})
        if isinstance(capture, dict) and capture.get('protocol') == ENVIRONMENT_CAPTURE_PROTOCOL:
            observed = capture.get('clock', {})
            lower, upper = observed.get('observed_after_ms'), observed.get('observed_by_ms')
            if (observed.get('domain') != 'environment' or type(lower) is not int
                    or type(upper) is not int or lower > upper
                    or observed.get('complete', capture.get('complete')) is not True):
                errors.append('Environment clock capture incomplete or invalid')
    return {'verified':not errors,'errors':sorted(set(errors)), 'contract_sha256':digest(contract),
            'checked_fields':len(contract['fields']),'business_results_asserted':False,
            **({'coverage_complete': not coverage_gaps, 'coverage_gaps': coverage_gaps}
               if delivery and modern else {}),
            **({'delivery_clock_validation': delivery_clock} if delivery else {})}

def require_snapshot(contract, snapshot, **kwargs):
    report=inspect_snapshot(contract,snapshot,**kwargs)
    if not report['verified']:
        raise MeasurementContractError('; '.join(report['errors']))
    return report

def inspect_export(contract, snapshots):
    errors=[];checked={}
    for stage,at in contract['stages'].items():
        if stage not in snapshots:
            errors.append('Missing stage '+stage);continue
        # Validate the serialized object, not only an in-memory projection.
        snapshot=json.loads(json.dumps(snapshots[stage],ensure_ascii=False,allow_nan=False))
        checked[stage]=inspect_snapshot(contract,snapshot,at_ms=at,delivery=True)
        errors.extend(stage+': '+e for e in checked[stage]['errors'])
    return {'verified':not errors,'errors':errors,'stages':checked,'contract_sha256':digest(contract),
            'coverage_complete': not errors and all(c.get('coverage_complete', True) for c in checked.values()),
            'business_results_asserted':False}


def inspect_aborted_export(contract, snapshots, *, unexecuted_stages, stage_order):
    """Separate an explicit execution cutoff from missing attempted evidence.

    Full scoring admission stays unchanged: ``verified`` still checks every
    declared stage. Only the actual attempted prefix can establish that an
    Agent failure, rather than a broken reader, ended the execution.
    """
    full = inspect_export(contract, snapshots)
    order = list(stage_order)
    omitted = list(unexecuted_stages)
    valid_suffix = (len(order) == len(set(order)) and set(order) == set(contract['stages'])
                    and len(omitted) == len(set(omitted))
                    and (not omitted or omitted == order[-len(omitted):])
                    and not any(stage in snapshots for stage in omitted))
    prefix_contract = {**contract, 'stages': {stage: at for stage, at in contract['stages'].items()
                                            if stage not in omitted}}
    prefix = inspect_export(prefix_contract, snapshots)
    return {**full, 'complete': full['verified'],
            'execution_prefix_verified': valid_suffix and prefix['verified'],
            'execution_prefix_errors': prefix['errors'] + ([] if valid_suffix else ['Invalid unexecuted stage suffix']),
            'expected_unexecuted_stages': omitted,
            'full_scoring_admission': full['verified']}
