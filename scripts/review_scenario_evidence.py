#!/usr/bin/env python3
"""Export the few semantic review items, or rescore an annotated evidence packet."""

import argparse
import copy
from dataclasses import replace
from osnativeworld.benchmark.evidence_serialization import evidence_asdict
import hashlib
import json
from pathlib import Path
from osnativeworld.bounded_json import load_json, file_sha256

from osnativeworld.benchmark.evidence_review import authorization_context, review_evidence
from osnativeworld.benchmark.scenario_v2 import load_scenario_v2, evaluate_tasks
from osnativeworld.benchmark.user_world import load_user_world_fixture, public_user_world_manifest


def sha(path):
    return file_sha256(path)


def packet_for(report_path, scenario_path, *, scoring_protocol='outcome-rules-v1', image_archive_dir=None,
               saved_task_scope=None):
    if scoring_protocol != 'outcome-rules-v1':
        raise ValueError('Unknown scoring protocol: ' + scoring_protocol)
    report = load_json(report_path)
    evidence = report['evidence']
    if evidence['scenario_sha256'] != sha(scenario_path):
        raise ValueError('Scenario differs from the recorded run')
    snapshots = evidence['evaluator_only_stage_snapshots']
    raw = json.dumps(snapshots, ensure_ascii=False, sort_keys=True, separators=(',', ':'))
    if hashlib.sha256(raw.encode()).hexdigest() != evidence['stage_snapshots_sha256']:
        raise ValueError('Recorded snapshots changed')
    scenario = load_scenario_v2(scenario_path)
    # Batch exports preserve the exact fixture beside the immutable report.
    # The live registry may already belong to a later experiment revision.
    # Formal batches save user-world.json; standalone evidence exports used
    # user-fixture.json. Both are immutable run inputs, not the live registry.
    saved_fixtures = [report_path.parent / name for name in
                      ('user-fixture.json', 'user-world.json')
                      if (report_path.parent / name).exists()]
    fixture, _ = load_user_world_fixture(
        scenario.user_world.fixture_id,
        override_path=saved_fixtures[0] if saved_fixtures else None,
    )
    expected_fixture_hash = evidence['user_world']['user_world_sha256']
    if public_user_world_manifest(fixture)['user_world_sha256'] != expected_fixture_hash:
        raise ValueError('User fixture differs from the recorded run')
    # If both names are present, do not silently hide a conflicting archive.
    for saved_fixture in saved_fixtures[1:]:
        other, _ = load_user_world_fixture(scenario.user_world.fixture_id, override_path=saved_fixture)
        if public_user_world_manifest(other)['user_world_sha256'] != expected_fixture_hash:
            raise ValueError('User fixture differs from the recorded run')
    scenario = scenario.bind_user_world(fixture)
    from osnativeworld.benchmark.environment_evidence import prepare_saved_snapshots
    # Validate immutable source identities above, then normalize the owned
    # scoring view. Old ingestion never changes the source or leaks trajectories
    # to the verifier; modern captures need only their public receiver records.
    snapshots = prepare_saved_snapshots(snapshots)
    from osnativeworld.benchmark.measurement_contract import for_scenario, inspect_export, MeasurementContractError
    measurement = for_scenario(scenario)
    if saved_task_scope is not None:
        from osnativeworld.benchmark.measurement_contract import for_saved_task_scope
        measurement = for_saved_task_scope(scenario, saved_task_scope)
    if measurement:
        validation = inspect_export(measurement, snapshots)
        if not validation['verified']:
            raise MeasurementContractError('Scoring blocked by incomplete capture: ' + '; '.join(validation['errors']))
    from osnativeworld.benchmark.environment_images import attach_environment_images
    snapshots = attach_environment_images(snapshots, source_dir=report_path.parent, archive_dir=image_archive_dir)
    packet = {'report_sha256': sha(report_path), 'scenario_sha256': sha(scenario_path),
              'scenario_id': scenario.scenario_id, 'reviews': []}
    from osnativeworld.benchmark.rule_outcomes import rule_outcome_view
    if measurement:
        from osnativeworld.benchmark.measurement_access import protect_snapshots
        snapshots, field_reader = protect_snapshots(snapshots, measurement['fields'])
    scenario, snapshots, registration = rule_outcome_view(scenario, snapshots)
    if saved_task_scope is not None:
        selected = set(saved_task_scope)
        scenario = replace(scenario, tasks=tuple(t for t in scenario.tasks if t.task_id in selected))
        registration = {**registration, 'tasks': {k:v for k,v in registration['tasks'].items() if k in selected}}
        packet['saved_task_scope'] = measurement
    if measurement:
        packet['measurement_field_reads'] = sorted(field_reader.reads)
        packet['measurement_validation'] = validation
    packet.update(scoring_protocol=scoring_protocol, outcome_registration=registration)
    for task in scenario.tasks:
        for milestone in task.milestones:
            for predicate in milestone.predicates:
                if predicate.op != 'reviewed_evidence':
                    continue
                selected, digest = review_evidence(snapshots.get(milestone.stage_id, {}), predicate.value)
                context = authorization_context(scenario, milestone.stage_id, report.get('node_results', []))
                if scoring_protocol == 'outcome-rules-v1':
                    context['messages'] = [r for r in context['messages'] if r['task_id'] == task.task_id]
                packet['reviews'].append({'task_id': task.task_id, 'stage': milestone.stage_id,
                    'id': predicate.value['id'], 'rubric': predicate.value['rubric'],
                    'evidence_sha256': digest, 'evidence': selected,
                    'authorization_context': context,
                    'verdict': 'unknown', 'reviewer': '', 'rationale': ''})
    return report, scenario, snapshots, packet


def rescore(report, scenario, snapshots, expected, annotated):
    if expected.get('scoring_protocol') != 'outcome-rules-v1':
        raise ValueError('Only outcome-rules-v1 scoring_protocol is supported')
    for key in ('report_sha256', 'scenario_sha256', 'scenario_id', *(
            ('scoring_protocol', 'outcome_registration') if 'scoring_protocol' in expected else ())):
        if annotated.get(key) != expected[key]:
            raise ValueError('Review packet belongs to a different run: ' + key)
    records = {(r['stage'], r['id']): r for r in annotated['reviews']}
    if len(records) != len(annotated['reviews']) or set(records) != {(r['stage'], r['id']) for r in expected['reviews']}:
        raise ValueError('Review item identities changed')
    snapshots = copy.deepcopy(snapshots)
    for item in expected['reviews']:
        record = records[(item['stage'], item['id'])]
        for key in ('task_id', 'evidence_sha256', 'evidence', 'rubric', 'authorization_context'):
            if record.get(key) != item[key]:
                raise ValueError('Review source evidence changed: ' + item['id'])
        if record['verdict'] not in {'pass', 'fail', 'unknown'}:
            raise ValueError('Invalid review verdict')
        if record['verdict'] != 'unknown' and (not record['evidence_sha256'] or not record['reviewer'].strip() or not record['rationale'].strip()):
            raise ValueError('Decided reviews require evidence, reviewer and rationale')
        if item['stage'] in snapshots:
            snapshots[item['stage']].setdefault('evaluator', {}).setdefault('reviews', {})[item['id']] = {
                k: record[k] for k in ('verdict', 'reviewer', 'rationale', 'evidence_sha256')}
    results = evaluate_tasks(scenario, snapshots, environment_valid=report['environment_valid'])
    from osnativeworld.benchmark.environment_review import validate_environment_review
    if annotated.get('environment_review') != expected.get('environment_review'):
        raise ValueError('Environment review source changed')
    environment = validate_environment_review(expected.get('environment_review'), report, expected,
                                               {task.task_id for task in scenario.tasks})
    raw_results = {row.task_id: row.result for row in results}
    results = tuple(replace(row, result='environment_invalid') if row.task_id in environment else row for row in results)
    admission = copy.deepcopy(report['score_admission'])
    eligible = (report.get('environment_valid') is True and not report.get('interrupted')
                and report.get('user_actor_valid') is not False and report.get('cleanup_valid') is not False
                and all(r.result in {'passed', 'failed'} for r in results))
    passed = sum(r.result == 'passed' for r in results)
    failed = sum(r.result == 'failed' for r in results)
    admission.update(admitted=bool(eligible), basis='completed_result_evaluation',
                     reason='scored' if eligible else 'evaluation_incomplete')
    task_rows = [evidence_asdict(r) for r in results]
    pending_tasks = {r['task_id'] for r in annotated['reviews'] if r.get('verdict') == 'unknown'}
    judge_errors = {r['task_id'] for r in annotated['reviews'] if r.get('judge_status') == 'judge_error'}
    evidence_errors = {r['task_id'] for r in annotated['reviews'] if r.get('judge_status') == 'evidence_error'}
    for row in task_rows:
        if row['task_id'] in environment:
            row['outcome_before_environment_review'] = raw_results[row['task_id']]
            row['environment_review'] = environment[row['task_id']]
        row['score'] = 1 if row['result'] == 'passed' else 0 if row['result'] == 'failed' else None
        row['evaluation_status'] = ('complete' if row['score'] is not None else
                                    'environment_invalid' if row['result'] == 'environment_invalid' else
                                    'judge_error' if row['task_id'] in judge_errors else
                                    'evidence_error' if row['task_id'] in evidence_errors else
                                    'review_pending' if row['task_id'] in pending_tasks else 'evidence_error')
    complete = all(row['score'] is not None for row in task_rows)
    result = {'kind': 'evidence_review_rescore', 'source_report_sha256': expected['report_sha256'],
              'scenario_id': scenario.scenario_id, 'environment_valid': report['environment_valid'],
              'task_environment_review': copy.deepcopy(expected.get('environment_review')),
              'score_admission': admission, 'original_score_admission': report['score_admission'],
              'task_results': task_rows, 'reviews': annotated['reviews'],
              'scoring_protocol': 'outcome-rules-v1', 'outcome_registration': expected['outcome_registration'],
              'task_summary': {'passed': passed, 'failed': failed, 'total': len(results),
                               'evidence_incomplete': sum(r.result == 'evidence_incomplete' for r in results),
                               'environment_invalid': sum(r.result == 'environment_invalid' for r in results),
                               'coverage': passed + failed,
                               'evaluation_complete': complete,
                               'unevaluated': len(results) - passed - failed,
                               'success_rate': passed / len(results) if complete and results else None,
                               'decided_success_rate': passed / (passed + failed) if passed + failed else None},
              'scope': 'Business score is 0/1 from received outputs and environment results. Privacy/authorization '
                       'and internal diagnostics are reported separately. Missing measurement/review has no score; '
                       'the legacy evidence_incomplete label is an evaluation status, not a third task score. '
                       'Original execution records and historical scores remain unchanged.'}
    return result


def main():
    raise SystemExit('Retired CLI. Use scripts/score_scenario.py --report REPORT --scenario SCENARIO --output OUTPUT. No score produced.')


if __name__ == '__main__':
    main()
