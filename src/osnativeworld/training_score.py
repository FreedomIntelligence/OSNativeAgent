"""Offline declarative scoring for registered training scenarios.

No live device or model requests; labels stay bound to their saved evidence.
"""
import argparse
from dataclasses import asdict
import hashlib
import json
from pathlib import Path
from .benchmark.measurement_contract import digest, inspect_export
from .benchmark.scenario_v2 import ScenarioV2, evaluate_tasks


def _hash(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def _save_once(path, value):
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    encoded = json.dumps(value, ensure_ascii=False, sort_keys=True, indent=2) + '\n'
    if path.exists():
        if path.read_text(encoding='utf-8') != encoded:
            raise ValueError('Existing immutable training score differs')
        return
    with path.open('x', encoding='utf-8') as stream:
        path.chmod(0o600)
        stream.write(encoded)


def check_counts(task):
    """Partial credit beside the 0/1 score: how many of the task's checks held.

    Milestones pass when all their predicates hold; minefields pass when never triggered. A check
    whose evidence is missing is counted separately, not as a failure.
    """
    rules = [(rule, 'milestone') for rule in task.milestones] + [(rule, 'minefield') for rule in task.minefields]
    unknown = {rule.rule_id for rule, _ in rules if not rule.passed and any(p.actual_missing for p in rule.predicates)}
    passed = [rule.rule_id for rule, _ in rules if rule.passed]
    failed = [rule.rule_id for rule, _ in rules if not rule.passed and rule.rule_id not in unknown]
    return {'passed': len(passed), 'total': len(rules), 'failed': failed, 'no_evidence': sorted(unknown)}


def score_training(report_path, scenario_path, output, *, measurement):
    report_path, scenario_path, output = map(Path, (report_path, scenario_path, output))
    report, raw = json.loads(report_path.read_text()), json.loads(scenario_path.read_text())
    scene = ScenarioV2.from_mapping(raw)
    if measurement.get('scope') != 'training_scenario' or measurement.get('formal_score_eligible') is not False:
        raise ValueError('Training scorer cannot label evaluation tasks')
    if report.get('scenario_id') != scene.scenario_id or measurement['scenario_id'] != scene.scenario_id:
        raise ValueError('Training score source identity mismatch')
    snapshots = report.get('evidence', {}).get('evaluator_only_stage_snapshots', {})
    validation = inspect_export(measurement, snapshots)
    valid = (report.get('environment_valid') is True and report.get('user_actor_valid') is True
             and report.get('cleanup_valid') is True and report.get('result') == 'completed'
             and not report.get('interrupted') and not report.get('subject_aborted') and validation['verified'])
    tasks = evaluate_tasks(scene, snapshots, environment_valid=bool(valid))
    complete = valid and all(task.evidence_complete for task in tasks)
    summary = {'protocol': 'osnative.training_score.v1', 'dataset_role': 'training',
        'status': 'complete' if complete else 'evaluation_incomplete', 'formal_score_eligible': False,
        'verification_identity': {'report_sha256': _hash(report_path), 'scenario_sha256': _hash(scenario_path),
            'measurement_sha256': digest(measurement)},
        'tasks': [{'task_id': task.task_id, 'score': int(task.result == 'passed'),
                   'evaluation_status': 'complete' if task.evidence_complete and valid else 'incomplete',
                   'checks': check_counts(task)} for task in tasks],
        'task_summary': {'total': len(tasks), 'passed': sum(task.result == 'passed' for task in tasks), 'evaluation_complete': bool(complete)},
        'measurement_validation': validation, 'agent_runs': 0, 'device_reads': 0, 'api_requests': 0}
    folder = output / digest(summary)
    _save_once(folder / 'score-summary.json', summary)
    _save_once(folder / 'result.json', {'task_results': [asdict(task) for task in tasks], **summary})
    return {**summary, 'summary': str(folder / 'score-summary.json')}



def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--report', type=Path, required=True)
    parser.add_argument('--scenario', type=Path, required=True)
    parser.add_argument('--measurement', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args(argv)
    print(json.dumps(score_training(args.report, args.scenario, args.output,
          measurement=json.loads(args.measurement.read_text())), ensure_ascii=False))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
