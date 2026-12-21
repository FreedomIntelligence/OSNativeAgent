"""The public directory is executable input, not a disconnected task catalogue."""
import copy
import json
from pathlib import Path
import shutil

import pytest

from osnativeworld.benchmark import bundle
from osnativeworld.benchmark.media_fixture import MediaFixture
from osnativeworld.benchmark.scenario_v2 import load_scenario_v2
from osnativeworld.benchmark.user_world import load_user_world_fixture
from run_osnative_benchmark import select

ROOT = Path(__file__).resolve().parents[1]
SCENE = ROOT / 'benchmark/scenarios/book_club_meetup/scenario.json'


def test_task_and_scene_directory_selectors_load_real_world_and_rules():
    scene = select('scene', scene=str(SCENE.parent))[0]
    task = select('task', task=str(SCENE.parent / 'tasks/T025'))[0]
    assert scene['scenario']['initial_scene'] == task['scenario']['initial_scene']
    original_events = [n for n in scene['scenario']['timeline'] if n['kind'] == 'world_event']
    task_events = [n for n in task['scenario']['timeline'] if n['kind'] == 'world_event']
    assert [(n['id'], n['at'], n['inject']) for n in task_events] == [
        (n['id'], n['at'], n['inject']) for n in original_events]
    assert task['scenario']['tasks'][0]['milestones']
    assert task['measurement']['task_contracts']
    assert not task['adaptation']['formal_score_eligible']


def test_editing_bundle_files_changes_loaded_rules_labels_and_world(tmp_path, monkeypatch):
    copy_root = tmp_path / 'benchmark/scenarios/book_club_meetup'
    shutil.copytree(SCENE.parent, copy_root)
    monkeypatch.setattr(bundle, 'ROOT', tmp_path)
    path = copy_root / 'scenario.json'
    before, _ = bundle.scene_bundle(path)
    score = copy_root / 'tasks/T025/scoring.json'
    scoring = json.loads(score.read_text())
    scoring['execution']['milestones'][0]['predicates'][0]['value']['count'] = 2
    score.write_text(json.dumps(scoring))
    metadata = copy_root / 'tasks/T025/task.json'
    value = json.loads(metadata.read_text())
    value['metadata']['business_tags'] = ['test-edited-tag']
    metadata.write_text(json.dumps(value))
    events = copy_root / 'world_events.json'
    value = json.loads(events.read_text())
    value[0]['inject'][0]['parameters']['test_marker'] = 'changed'
    events.write_text(json.dumps(value))
    after, entry = bundle.scene_bundle(path)
    assert after['tasks'][0] != before['tasks'][0]
    assert entry['tasks'][0]['business_tags'] == ['test-edited-tag']
    assert after['timeline'] != before['timeline']
    assert before['initial_scene'] == after['initial_scene']
    # A missing shared event must fail clearly, not silently disappear.
    events.write_text(json.dumps(value[1:]))
    with pytest.raises(ValueError, match='every node exactly once'):
        bundle.load_json(path)


def test_saved_expanded_scenario_is_portable_and_current_fixtures_and_media_load(tmp_path):
    suite = bundle.load_json(bundle.SUITE)
    media_count = 0
    for entry in suite['scenarios']:
        path = ROOT / entry['path']
        raw = bundle.load_json(path)
        saved = tmp_path / (path.parent.name + '.json')
        saved.write_text(json.dumps(raw))
        assert load_scenario_v2(saved) == load_scenario_v2(path)
        fixture, fixture_path = load_user_world_fixture(raw['user_world']['fixture_id'])
        assert fixture_path == ROOT / entry['user_fixture_path']
        assert fixture['fixture_id'] == raw['user_world']['fixture_id']
        if 'media' in raw['initial_scene']:
            # Constructor validates the real asset manifest and bytes, without adb.
            MediaFixture('unused-no-device', 'adb', raw['initial_scene']['media'])
            media_count += 1
    assert media_count > 0
