"""Load the public benchmark tree into the existing execution/scoring interfaces.

Bundle files are the source of truth. Expanded JSON remains supported for saved
runs; no generated second copy of the current suite or scenarios is maintained.
"""
from pathlib import Path
import hashlib
import json

ROOT = Path(__file__).resolve().parents[3]
SUITE = ROOT / 'benchmark/suite.json'
SCENE_PROTOCOL = 'osnativeworld.benchmark.scenario_bundle.v1'
SUITE_PROTOCOL = 'osnativeworld.benchmark.bundle_suite.v1'


def _unique(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError('Duplicate JSON key: ' + key)
        result[key] = value
    return result


def raw_json(path):
    from osnativeworld.bounded_json import load_json as bounded_load_json
    return bounded_load_json(path)


def relative_file(base, name):
    path = (base / name).resolve()
    if not path.is_relative_to(base.resolve()) or not path.is_file():
        raise ValueError('Missing or out-of-bundle input: ' + str(name))
    return path


def _hash(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def scene_bundle(path):
    path = Path(path).resolve()
    manifest = raw_json(path)
    base = path.parent
    initial = raw_json(relative_file(base, manifest['initial_state']))
    fixture = relative_file(base, manifest['user_fixture'])
    if raw_json(fixture)['fixture_id'] != manifest['user_world']['fixture_id']:
        raise ValueError('Scene user fixture identity differs')
    nodes = raw_json(relative_file(base, manifest['world_events']))
    tasks, cards, event_specs = [], [], []
    for task_path in manifest['tasks']:
        file = relative_file(base, task_path)
        task = raw_json(file)
        if task.get('protocol') != 'osnativeworld.benchmark.task_bundle.v1':
            raise ValueError('Expected a task bundle: ' + str(file))
        if (file.parent / task['scenario']).resolve() != path:
            raise ValueError('Task belongs to another scenario: ' + str(file))
        score = raw_json(relative_file(file.parent, task['scoring']))
        events = raw_json(relative_file(file.parent, task['events']))
        execution = {**task['execution'], **score['execution']}
        card = {**task['metadata'], **score['registration']}
        if not task['task_id'] == execution['task_id'] == card['task_id']:
            raise ValueError('Task identity differs between metadata and scoring')
        turns = events['user_turns']
        if any(n['kind'] != 'user_turn' or n['task_id'] != task['task_id'] for n in turns):
            raise ValueError('Task user turn has another owner')
        card['public_requests'] = [{'node_id': n['id'], 'message': n['message']} for n in turns]
        tasks.append(execution); cards.append(card); event_specs.append(events)
        nodes.extend(turns)
    ids = [n['id'] for n in nodes]
    order = manifest['timeline']
    if len(ids) != len(set(ids)) or len(order) != len(set(order)) or set(order) != set(ids):
        raise ValueError('Timeline must reference every node exactly once')
    if len(tasks) != len({t['task_id'] for t in tasks}):
        raise ValueError('Duplicate task in scene')
    by_id = {n['id']: n for n in nodes}
    for card, events in zip(cards, event_specs):
        for key in ('dynamic_events', 'context_events'):
            if key not in events:
                continue
            card[key] = []
            for reference in events[key]:
                node = by_id.get(reference['node_id'])
                if node is None or node['kind'] != 'world_event':
                    raise ValueError('Unknown World event: ' + reference['node_id'])
                card[key].append({**reference, 'templates': [i['template'] for i in node['inject']]})
    raw = {k: manifest[k] for k in ('scenario_id', 'status', 'user_world')}
    raw.update(protocol='osnativeworld.benchmark.scenario.v2', initial_scene=initial,
               tasks=tasks, timeline=[by_id[n] for n in order])
    entry = {**manifest['registration'], 'path': str(path.relative_to(ROOT)),
             'sha256': _hash(path), 'user_fixture_path': str(fixture.relative_to(ROOT)),
             'user_fixture_sha256': _hash(fixture), 'tasks': cards}
    if entry['id'] != raw['scenario_id']:
        raise ValueError('Scene registration identity differs')
    return raw, entry


def load_json(path):
    path = Path(path).resolve()
    value = raw_json(path)
    if not isinstance(value, dict):
        return value
    if value.get('protocol') == SCENE_PROTOCOL:
        return scene_bundle(path)[0]
    if value.get('protocol') == SUITE_PROTOCOL:
        entries = [scene_bundle(relative_file(path.parent, name))[1] for name in value['scenarios']]
        if len({e['id'] for e in entries}) != len(entries):
            raise ValueError('Duplicate scenario in suite')
        if len(entries) != value['scenario_count'] or sum(len(e['tasks']) for e in entries) != value['task_count']:
            raise ValueError('Suite counts differ from loaded tasks/scenes')
        return {**value, 'protocol': 'osnativeworld.benchmark.execution_suite.v4', 'scenarios': entries}
    return value


def fixture_path(fixture_id):
    """Resolve current scene fixtures without falling back to a stale copy."""
    for name in raw_json(SUITE)['scenarios']:
        scene_path = relative_file(SUITE.parent, name)
        scene = raw_json(scene_path)
        if scene['user_world']['fixture_id'] == fixture_id:
            return relative_file(scene_path.parent, scene['user_fixture'])
    return None
