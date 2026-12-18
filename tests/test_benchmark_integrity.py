"""Validate benchmark definitions, scoring contracts and environment inputs."""
import copy
import json
from dataclasses import replace
from pathlib import Path
from osnativeworld.benchmark.bundle import load_json

import pytest

from osnativeworld.benchmark import v4_rule_outcomes as outcomes
from osnativeworld.benchmark.product_baseline import validate_product_baseline_inputs
from osnativeworld.benchmark.scenario_v2 import ScenarioV2
from osnativeworld.benchmark.measurement_contract import for_saved_task_scope, for_scenario, validate_entry
from osnativeworld.benchmark.world_catalog import MobileWorldCatalog

ROOT = Path(__file__).resolve().parents[1]


def test_public_measurement_contracts_match_current_fields_and_tasks():
    suite = load_json(outcomes.SUITE)
    count = 0
    for entry in suite['scenarios']:
        raw = load_json(ROOT / entry['path'])
        assert validate_entry(entry, raw)['verified']
        scenario = ScenarioV2.from_mapping(raw)
        assert outcomes.registration(scenario)[1]['id'] == entry['id']
        count += len(entry['tasks'])
    assert count == 88


def test_all_scenarios_load_with_scoring_user_and_environment_inputs():
    suite = load_json(outcomes.SUITE)
    assert len(suite['scenarios']) == 16
    count = 0
    for entry in suite['scenarios']:
        scenario = ScenarioV2.from_mapping(load_json(ROOT / entry['path']))
        assert outcomes.registration(scenario)[1]['id'] == entry['id']
        bound = scenario.bind_user_world(json.loads((ROOT / entry['user_fixture_path']).read_text()))
        assert outcomes.registration(bound)[1]['id'] == entry['id']
        count += len(scenario.tasks)
    assert count == 88
    assert MobileWorldCatalog.load().profile('osnative-18')
    report = validate_product_baseline_inputs(ROOT)
    assert report['verified'] and report['app_count'] == 9


@pytest.mark.parametrize('validation', ['standard', 'audit'])
def test_scoring_allows_source_edits_but_rejects_different_task_contracts(tmp_path, monkeypatch, validation):
    monkeypatch.setenv('OSNATIVE_VALIDATION', validation)
    suite = copy.deepcopy(load_json(outcomes.SUITE))
    entry = suite['scenarios'][0]
    scenario = ScenarioV2.from_mapping(load_json(ROOT / entry['path']))
    suite['scorer_sources'] = {'unregistered_scorer.py': 'obsolete'}
    entry['sha256'] = entry['user_fixture_sha256'] = 'obsolete'
    path = tmp_path / 'suite.json'
    path.write_text(json.dumps(suite))
    monkeypatch.setattr(outcomes, 'SUITE', path)
    assert outcomes.registration(scenario)[1]['id'] == entry['id']
    with pytest.raises(ValueError, match='scoring contract differs'):
        outcomes.registration(replace(scenario, tasks=scenario.tasks[:-1]))
    changed = replace(scenario.timeline[0], at_ms=scenario.timeline[0].at_ms + 1)
    with pytest.raises(ValueError, match='scoring contract differs'):
        outcomes.registration(replace(scenario, timeline=(changed, *scenario.timeline[1:])))


def test_saved_task_scope_uses_current_required_stages(tmp_path):
    suite = copy.deepcopy(load_json(outcomes.SUITE))
    entry, card = next((entry, card) for entry in suite['scenarios'] for card in entry['tasks']
                       if not card.get('lineage', {}).get('rule_alias'))
    scenario = ScenarioV2.from_mapping(load_json(ROOT / entry['path']))
    card['measurement_contract'] = {'required_stages': ['obsolete_stage']}
    path = tmp_path / 'suite.json'
    path.write_text(json.dumps(suite))
    current = for_scenario(scenario, path)
    required = next(c['required_stages'] for c in current['task_contracts'] if c['task_id'] == card['task_id'])
    scoped = for_saved_task_scope(scenario, [card['task_id']], path)
    assert set(required) <= scoped['stages'].keys()
    assert 'obsolete_stage' not in scoped['stages']
    assert scoped['initial_ms'] == min(scoped['stages'].values())
