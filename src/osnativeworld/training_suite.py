"""Register externally generated training tasks and validate portable suites.

This module creates no tasks. A paradigm generator supplies scenario JSON, task
cards and a user fixture; registration compiles and hashes their contracts.
"""
import argparse
import hashlib
import json
from pathlib import Path
import re

from .artifact_paths import inside_reference
from .benchmark.measurement_contract import compile_task, digest
from .benchmark.bundle import load_json
from .benchmark.scenario_v2 import ScenarioV2

ROOT = Path(__file__).resolve().parents[2]
PROTOCOL = 'osnative.training_suite.v1'
SOURCE_PROTOCOL = 'osnative.training_tasks.v1'
SCORING_PROTOCOL = 'osnative.training_score.v1'


def _hash(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def _save(path, value):
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    with path.open('x', encoding='utf-8') as handle:
        path.chmod(0o600)
        json.dump(value, handle, indent=2, ensure_ascii=False)
        handle.write('\n')


def _name(value, field):
    if not isinstance(value, str) or not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9_.-]{0,119}', value):
        raise ValueError(f'{field} must be a simple nonempty identifier')
    return value


def training_contract(raw, cards):
    scene = ScenarioV2.from_mapping(raw)
    scene.validate_execution_contract()
    task_ids = [task.task_id for task in scene.tasks]
    card_ids = [card['task_id'] for card in cards]
    if not task_ids or len(card_ids) != len(set(card_ids)) or set(card_ids) != set(task_ids):
        raise ValueError('Training cards must match every task exactly once')
    # This protocol promises only the declarative scenario predicates it scores.
    # Future semantic/business scorers need their own explicit protocol/adapter.
    if any(card.get(key) for card in cards for key in ('business_checks', 'rubrics', 'rubric')):
        raise ValueError('Training score v1 supports scenario predicates only; custom business/rubric scoring needs an adapter')
    if any(not task['milestones'] or any(not milestone.get('predicates') for milestone in task['milestones']) for task in raw['tasks']):
        raise ValueError('Training outcomes need explicit nonempty milestone predicates')
    contracts = [compile_task(card, raw) for card in cards]
    fields = {field['path']: field for contract in contracts for field in contract['fields']}
    return {'scenario_id': scene.scenario_id, 'fields': list(fields.values()),
            'apps': sorted({owner for contract in contracts for owner in contract['owners']}),
            'task_contracts': contracts, 'stages': {node.node_id: node.at_ms for node in scene.timeline},
            'source_sha256': digest({'scenario': raw, 'cards': cards}), 'initial_ms': scene.start_at_ms,
            'scope': 'training_scenario', 'formal_score_eligible': False}


def _validate_entries(entries, root, fixture):
    if not isinstance(entries, list) or not entries:
        raise ValueError('A training source needs externally generated scenes')
    evaluation = load_json(ROOT / 'benchmark/suite.json')
    evaluation_ids = {task['task_id'] for entry in evaluation['scenarios'] for task in entry['tasks']}
    names, tasks = set(), set()
    prepared = []
    for entry in entries:
        name = _name(entry['id'], 'Scene id')
        template = _name(entry['template_id'], 'Template id')
        group = entry.get('split_group', 'training_template:' + template)
        if not isinstance(group, str) or not group.strip():
            raise ValueError('split_group must identify a scenario or template family')
        if name in names:
            raise ValueError('Duplicate training scene id')
        names.add(name)
        path, cards_path = inside_reference(root, entry['path']), inside_reference(root, entry['cards'])
        raw, cards = json.loads(path.read_text()), json.loads(cards_path.read_text())['tasks']
        contract = training_contract(raw, cards)
        ids = [task['task_id'] for task in raw['tasks']]
        if raw['scenario_id'] != name or raw.get('user_world', {}).get('fixture_id') != fixture['fixture_id']:
            raise ValueError('Scene or user fixture identity differs from registration')
        if set(ids) & (tasks | evaluation_ids):
            raise ValueError('Training task IDs must be unique and separate from the evaluation set')
        tasks.update(ids)
        prepared.append((entry, raw, cards, contract, group))
    return prepared


def register_training(source, output):
    source, output = Path(source).resolve(), Path(output).resolve()
    if output.exists():
        raise ValueError('Registration output already exists; choose a new directory')
    manifest = json.loads(source.read_text())
    if manifest.get('protocol') != SOURCE_PROTOCOL or manifest.get('dataset_role') != 'training':
        raise ValueError('Expected osnative.training_tasks.v1 with dataset_role training')
    fixture = json.loads(inside_reference(source.parent, manifest['user_fixture']).read_text())
    prepared = _validate_entries(manifest['scenarios'], source.parent, fixture)
    output.mkdir(parents=True, mode=0o700)
    _save(output / 'user-world.json', fixture)
    entries = []
    for entry, raw, cards, contract, group in prepared:
        folder = output / 'scenarios' / entry['id']
        _save(folder / 'scenario.json', raw)
        _save(folder / 'task-cards.json', {'tasks': cards})
        entries.append({'id': entry['id'], 'template_id': entry['template_id'], 'split_group': group,
            'path': f'scenarios/{entry["id"]}/scenario.json', 'scenario_sha256': _hash(folder / 'scenario.json'),
            'cards': f'scenarios/{entry["id"]}/task-cards.json', 'cards_sha256': _hash(folder / 'task-cards.json'),
            'measurement_sha256': digest(contract), 'task_ids': [task['task_id'] for task in raw['tasks']]})
    suite = {'protocol': PROTOCOL, 'dataset_role': 'training', 'scoring_protocol': SCORING_PROTOCOL,
             'user_fixture': 'user-world.json', 'user_fixture_sha256': _hash(output / 'user-world.json'),
             'scenario_count': len(entries), 'task_count': sum(len(entry['task_ids']) for entry in entries),
             'template_count': len({entry['template_id'] for entry in entries}), 'scenarios': entries}
    _save(output / 'suite.json', suite)
    return suite


def select_training(suite_path, scenes=None):
    suite_path = Path(suite_path).resolve()
    suite = json.loads(suite_path.read_text())
    if suite.get('protocol') != PROTOCOL or suite.get('dataset_role') != 'training' or suite.get('scoring_protocol') != SCORING_PROTOCOL:
        raise ValueError('Expected a registered training suite and supported scoring protocol')
    root = suite_path.parent
    fixture = inside_reference(root, suite['user_fixture'])
    if _hash(fixture) != suite['user_fixture_sha256']:
        raise ValueError('Training user fixture changed')
    prepared = _validate_entries(suite['scenarios'], root, json.loads(fixture.read_text()))
    selectors, jobs = set(scenes or []), []
    for entry, raw, cards, contract, group in prepared:
        path, cards_path = inside_reference(root, entry['path']), inside_reference(root, entry['cards'])
        if (_hash(path) != entry['scenario_sha256'] or _hash(cards_path) != entry['cards_sha256']
                or digest(contract) != entry['measurement_sha256']
                or [task['task_id'] for task in raw['tasks']] != entry['task_ids']):
            raise ValueError('Training source or measurement contract changed; register a new suite')
        if selectors and entry['id'] not in selectors and entry['template_id'] not in selectors:
            continue
        jobs.append({'name': entry['id'], 'source': str(path), 'source_sha256': _hash(path),
            'user_fixture': str(fixture), 'user_fixture_sha256': _hash(fixture), 'scenario': raw,
            'measurement': contract, 'adaptation': None, 'dataset_role': 'training',
            'split_group': group, 'template_id': entry['template_id'], 'suite_sha256': _hash(suite_path)})
    if not jobs or selectors - {entry['id'] for entry in suite['scenarios']} - {entry['template_id'] for entry in suite['scenarios']}:
        raise ValueError('Unknown or empty training scene selection')
    return jobs


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    operation = parser.add_mutually_exclusive_group(required=True)
    operation.add_argument('--source', type=Path, help='Manifest produced by your external task generator')
    operation.add_argument('--suite', type=Path, help='Validate an already registered suite without running anything')
    parser.add_argument('--output', type=Path, help='Fresh registration directory for --source')
    args = parser.parse_args(argv)
    if args.source:
        if args.output is None:
            parser.error('--source requires --output')
        result = register_training(args.source, args.output)
        print(json.dumps({key: result[key] for key in ('scenario_count', 'task_count', 'template_count')}, ensure_ascii=False))
    else:
        if args.output is not None:
            parser.error('--output applies only to --source')
        print(json.dumps({'verified': True, 'scenes': len(select_training(args.suite)), 'model_calls': 0}))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
