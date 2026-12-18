"""Nonempty navigation ledgers must use the same capture/scoring schema."""
import json
import re
from types import SimpleNamespace

import pytest

from osnativeworld.benchmark.measurement_access import EvidenceReadError, protect_snapshots
from osnativeworld.benchmark.measurement_contract import CAPABILITIES, inspect_snapshot
from osnativeworld.benchmark.phoneworld_world import PHONEWORLD_APP_SPECS
from osnativeworld.benchmark.rule_facts import Facts
from osnativeworld.benchmark.rule_outcomes import _route_business_constraints


def fields():
    return [f for f in json.loads(CAPABILITIES.read_text())['apps']['mgaode']
            if f['path'].startswith('apps.mgaode.navigation_events')]


def event(kind='start_navigation', destination='故宫博物院'):
    return {'id':1, 'event_type':kind, 'target_type':'route', 'target_id':42,
            'payload':'驾车|三里屯太古里->'+destination}


def snapshot(events):
    return {'apps':{'mgaode':{'navigation_events':events}, 'mdidi':{'user_orders':[]}}}


def outcome(raw):
    declarations = fields()+[{'path':'apps.mdidi.user_orders','type':'array'}]
    protected, _ = protect_snapshots({'final':raw}, declarations)
    facts = Facts(SimpleNamespace(timeline=[SimpleNamespace(node_id='final')]), protected)
    task = SimpleNamespace(task_id='v3_t072')
    return _route_business_constraints(facts,task,['三里屯太古里'],'故宫博物院')[-1].passed


@pytest.mark.parametrize('events,expected', [
    ([], True), ([event('overview_route')], True), ([event('exit_navigation')], True),
    ([event(destination='其他目的地')], True), ([event()], False),
])
def test_empty_and_populated_ledgers_preserve_business_rubric(events, expected):
    raw=snapshot(events)
    assert inspect_snapshot({'fields':fields(),'initial_ms':None},raw)['verified']
    assert outcome(raw) is expected


@pytest.mark.parametrize('column',['id','event_type','target_type','target_id','payload'])
def test_capture_rejects_missing_row_columns_instead_of_fabricating_empty(column):
    row=event(); del row[column]
    result=inspect_snapshot({'fields':fields(),'initial_ms':None},snapshot([row]))
    assert not result['verified']
    assert any(column in error for error in result['errors'])


@pytest.mark.parametrize('column',['event_type','payload'])
def test_scorer_rejects_missing_required_reads(column):
    row=event(); del row[column]
    with pytest.raises(EvidenceReadError,match='Missing scoring field'):
        outcome(snapshot([row]))


def test_legacy_table_only_schema_exposes_nonempty_regression():
    declared=[f for f in fields() if f['path']=='apps.mgaode.navigation_events']
    protected,_=protect_snapshots({'final':snapshot([event()])}, declared)
    with pytest.raises(EvidenceReadError,match='Undeclared scoring field'):
        protected['final']['apps']['mgaode']['navigation_events'][0]['event_type']


def test_navigation_declaration_matches_capture_even_when_reset_table_is_empty():
    spec=PHONEWORLD_APP_SPECS['mgaode']
    sql=spec.projections['navigation_events']
    columns={s.strip() for s in re.search(r'SELECT (.*?) FROM ',sql).group(1).split(',')}
    columns-=spec.volatile_fields
    declared={f['path'].split('.')[-1] for f in fields() if '.*.' in f['path']}
    assert declared==columns


def test_missing_table_is_measurement_error_and_unknown_column_still_rejected():
    raw=snapshot([]);del raw['apps']['mgaode']['navigation_events']
    assert not inspect_snapshot({'fields':fields(),'initial_ms':None},raw)['verified']
    row=event();row['undeclared']='x'
    protected,_=protect_snapshots({'final':snapshot([row])},fields())
    with pytest.raises(EvidenceReadError,match='Undeclared scoring field'):
        protected['final']['apps']['mgaode']['navigation_events'][0]['undeclared']
