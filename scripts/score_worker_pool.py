#!/usr/bin/env python3
"""Score completed pool evidence with the repository's existing scene scorer."""
from __future__ import annotations

import argparse
import csv
import hashlib
import json
import os
from pathlib import Path
import sys
import time

ROOT = Path(__file__).resolve().parents[1]


def sha(path):
    from osnativeworld.bounded_json import file_sha256
    return file_sha256(path)


def save(path, value):
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    temporary = path.with_name(path.name + '.tmp')
    with temporary.open('w', encoding='utf-8') as stream:
        os.chmod(temporary, 0o600)
        json.dump(value, stream, ensure_ascii=False, indent=2)
        stream.write('\n')
        stream.flush()
        os.fsync(stream.fileno())
    temporary.replace(path)


def aggregate_user_questions(rows):
    metrics = [row.get('user_activations') or {} for row in rows]
    complete = bool(metrics) and all(
        m.get('complete') is True and all(type(m.get(k)) is int and m[k] >= 0
                                         for k in ('ask_user_count', 'ask_user_call_count')) for m in metrics)
    def known(metric, field):
        value = metric.get('known_' + field, metric.get(field, 0))
        return value if type(value) is int and value >= 0 else 0
    def add(field):
        total = {}
        for metric in metrics:
            for key, value in (metric.get(field) or {}).items():
                total[key] = total.get(key, 0) + value
        return total
    counted = complete and all(type(m.get('count')) is int for m in metrics)
    purposes_known = all(isinstance(m.get('counts_by_purpose'), dict) for m in metrics)
    return {'complete': complete,
            'count': sum(m['count'] for m in metrics) if counted else None,
            'known_count': sum(known(m, 'count') for m in metrics),
            'counts_by_kind': add('counts_by_kind'),
            'counts_by_purpose': add('counts_by_purpose') if purposes_known else None,
            'ask_user_count_complete': complete,
            'ask_user_count': sum(m['ask_user_count'] for m in metrics) if complete else None,
            'known_ask_user_count': sum(known(m, 'ask_user_count') for m in metrics),
            'ask_user_call_count': sum(m['ask_user_call_count'] for m in metrics) if complete else None,
            'known_ask_user_call_count': sum(known(m, 'ask_user_call_count') for m in metrics),
            'ask_user_count_unit': 'individual_question',
            'ask_user_count_source': 'observer_user_activation_receipts',
            'question_count_unit': 'individual_question',
            'question_count_source': 'observer_user_activation_receipts',
            'scored_scenarios': len(rows),
            'scope': 'count: every observed user request, including approvals and trusted confirmations '
                     '(evaluation.user_requests). ask_user_*: questions only; provider repairs excluded.'}


def pool_summary(jobs, completed, identity, planned_scenes, missing_tasks):
    """Totals are disposable projections of verified scene artifacts."""
    rows = [completed[job['name']] for job in jobs if job['name'] in completed]
    task_rows = [{'scene': row['name'], **task} for row in rows for task in row['tasks']] + missing_tasks
    decided = [task for task in task_rows if task['evaluation_status'] == 'complete' and task['score'] in (0, 1)]
    passed = sum(task['score'] == 1 for task in decided)
    selected_complete = len(rows) == len(jobs) and all(row['task_evaluation_complete'] for row in rows)
    task_complete = selected_complete and len(rows) == planned_scenes and len(decided) == len(task_rows)
    metric_complete = len(rows) == planned_scenes and all(row['metrics_complete'] for row in rows)
    return {'protocol': 'osnative.pool_score_summary.v1',
            'status': 'complete' if task_complete else 'evaluation_incomplete',
            'path_base': 'scoring_output_directory',
            'source_summary_sha256': identity['source_summary_sha256'],
            'planned_scenes': planned_scenes, 'scored_scenes': len(rows),
            'selected_scenes': len(jobs), 'selected_scoring_complete': selected_complete,
            'missing_capture_tasks': missing_tasks,
            'evaluation_complete': task_complete, 'task_scoring_complete': task_complete,
            'metrics_complete': metric_complete, 'scoring_complete': task_complete,
            'assessment_complete': task_complete and metric_complete,
            'tasks': task_rows, 'total_tasks': len(task_rows), 'decided_tasks': len(decided),
            'passed': passed, 'failed': len(decided) - passed,
            'unresolved_tasks': len(task_rows) - len(decided),
            'success_rate': passed / len(task_rows) if task_complete and task_rows else None,
            'user_activations': aggregate_user_questions(rows),
            'api_requests': sum(row['api_requests'] for row in rows),
            'pending_metric_reviews': sum(row['pending_metric_reviews'] for row in rows),
            'scenes': rows}


def verified_scene(output, row, job):
    """Check both result and summary before rebuilding a cached scene row."""
    from osnativeworld.artifact_paths import inside_reference, relative_reference
    from score_saved_batch import validate_artifact

    hashes = row.get('artifact_sha256')
    if not isinstance(hashes, dict) or not hashes:
        raise ValueError('Saved scene lacks result checksums: ' + job['name'])
    for reference, expected in hashes.items():
        path = inside_reference(output, reference)
        if not path.is_file() or sha(path) != expected:
            raise ValueError('Saved score changed or missing: ' + reference)
    summary_path = inside_reference(output, row['score_summary'])
    summary = json.loads(summary_path.read_text())
    result_path = (summary_path.parent / summary.get('result', 'result.json')).resolve()
    for path in (summary_path, result_path):
        reference = relative_reference(path, output)
        if not path.is_relative_to(output) or reference not in hashes:
            raise ValueError('Saved score lacks a registered result or summary: ' + job['name'])
    result = json.loads(result_path.read_text())
    for path, value in ((summary_path, summary), (result_path, result)):
        if 'artifact_sha256' in value:
            validate_artifact(path)
    verification = summary['verification_identity']
    if verification != row['verification_identity'] or verification != result['verification_identity']:
        raise ValueError('Saved result and summary identities disagree: ' + job['name'])
    if summary.get('protocol') == 'osnativeworld.scene_score.v1':
        expected = job['source_identity']
        if any(verification.get(key) != value for key, value in expected.items()):
            raise ValueError('Saved score belongs to different evidence: ' + job['name'])
    tasks = [{key: task[key] for key in ('task_id', 'score', 'evaluation_status')}
             for task in result.get('task_results', result.get('tasks', []))]
    if tasks != summary['tasks'] or not tasks:
        raise ValueError('Saved result and summary task scores disagree: ' + job['name'])
    if 'task_summary' in result and result['task_summary'] != summary.get('task_summary'):
        raise ValueError('Saved task summaries disagree: ' + job['name'])
    user_metrics = summary.get('user_activations')
    if ('required_metrics' in result and
            result['required_metrics']['user_activations'] != user_metrics):
        raise ValueError('Saved question metrics disagree: ' + job['name'])
    task_done = summary.get('task_summary', {}).get('evaluation_complete', summary['status'] == 'complete')
    return {'name': job['name'], 'status': summary['status'],
            'task_evaluation_complete': task_done,
            'pending_metric_reviews': summary.get('pending_metric_reviews', 0),
            'pending_local_reviews': summary.get('pending_local_reviews', 0),
            'metrics_complete': summary.get('metrics_complete', summary['status'] == 'complete'),
            'metrics_status': summary.get('metrics_status'),
            'rules_first_status': summary.get('rules_first_status'),
            'judge_errors': summary.get('judge_errors', 0),
            'score_summary': relative_reference(summary_path, output),
            'score_summary_sha256': sha(summary_path), 'artifact_sha256': hashes,
            'verification_identity': verification, 'tasks': tasks,
            'user_activations': user_metrics, 'api_requests': row.get('api_requests', 0)}


def current_program_identity(report, scenario):
    """Recompute checks without a judge before reusing a completed scene."""
    import tempfile
    from score_saved_batch import current_evaluator, score_scene

    with tempfile.TemporaryDirectory(prefix='osnative-score-checks-') as temporary:
        result, _, _ = score_scene(report, scenario, Path(temporary), current_evaluator())
    return result['verification_identity']


def save_scene_checkpoint(output, fingerprint, row):
    from score_saved_batch import digest
    receipt = {'protocol': 'osnative.pool_scene_checkpoint.v1', 'fingerprint': fingerprint, 'scene': row}
    save(output / 'checkpoints' / (row['name'] + '.json'), {**receipt, 'artifact_sha256': digest(receipt)})


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--repo', type=Path, default=ROOT)
    parser.add_argument('--env-file', type=Path)
    parser.add_argument('--program-only', action='store_true')
    parser.add_argument('--allow-partial', action='store_true',
                        help='Score completed scenes; keep uncaptured tasks unknown and the full benchmark incomplete')
    parser.add_argument('--resume', action='store_true')
    parser.add_argument('--retry-judge-errors', action='store_true',
                        help='Retry cached request/protocol errors; completed checks are reused')
    parser.add_argument('--judge-retries', type=int, default=0,
                        help='Additional bounded rounds for transient judge errors (default: 0)')
    parser.add_argument('--dry-run', action='store_true')
    args = parser.parse_args(argv)
    if args.judge_retries < 0 or args.judge_retries > 10:
        parser.error('--judge-retries must be in 0..10')
    if args.program_only and (args.retry_judge_errors or args.judge_retries):
        parser.error('Judge retries require full scoring')
    root, run, output = args.repo.resolve(), args.run.resolve(), args.output.resolve()
    if not (root / 'scripts/score_scenario.py').is_file():
        parser.error('Run from the repository root, or provide --repo')
    sys.path[:0] = [str(root / 'src'), str(root / 'scripts')]
    from osnativeworld.artifact_paths import inside_reference, relative_reference
    from osnativeworld.worker_queue import verify_completed
    from judge_config import judge_policy, load_judge
    from score_scenario import score
    from score_saved_batch import source_identity, validate_artifact

    if output == run or output.is_relative_to(run) or run.is_relative_to(output):
        parser.error('Use a separate output directory outside the saved run')
    saved = json.loads((run / 'summary.json').read_text())
    if saved.get('mode') != 'pool' or saved.get('dataset_role') != 'evaluation':
        parser.error('This command accepts completed evaluation worker pools')
    rows = saved.get('scenes', [])
    if not rows or (not args.allow_partial and (not saved.get('queue_complete') or len(rows) != saved.get('planned_scenes'))):
        parser.error('Complete/resume the capture queue before batch judging')
    planned_scenes = saved['planned_scenes']
    queue_path = run / 'queue.json'
    queue = json.loads(queue_path.read_text()) if queue_path.is_file() else None
    if queue is not None:
        for row in queue['jobs']:
            if row['status'] != 'complete' and not args.allow_partial:
                parser.error('Capture queue is not complete')
            if row['status'] == 'complete':
                verify_completed(run, row)
        complete_names = {row['name'] for row in queue['jobs'] if row['status'] == 'complete'}
        if {row['name'] for row in rows} != complete_names or len(queue['jobs']) != planned_scenes:
            parser.error('Saved summary and capture queue disagree')
    elif args.allow_partial or (run / 'registration.json').is_file():
        parser.error('Registered capture pools require queue.json; summary-only legacy pools must be complete')
    missing_tasks = []
    if args.allow_partial:
        registration = json.loads((run / 'registration.json').read_text())
        if {job['name'] for job in registration['jobs']} != {row['name'] for row in queue['jobs']}:
            parser.error('Capture registration and queue disagree')
        missing_tasks = [{'scene': job['name'], 'task_id': task['task_id'], 'score': None,
                          'evaluation_status': 'capture_incomplete'}
                         for job in registration['jobs'] if job['name'] not in complete_names
                         for task in job['scenario']['tasks']]
    jobs, names = [], set()
    for row in rows:
        name = row['name']
        if Path(name).name != name or name in {'', '.', '..'} or name in names:
            parser.error('Scene names must be unique basenames')
        names.add(name)
        if row.get('execution_valid') is not True or row.get('formal_score_eligible') is not True:
            parser.error('Saved scene is invalid or is an isolated development task: ' + name)
        report = inside_reference(run, row['report'])
        scene = inside_reference(run, row['scene_dir']) / 'scenario.json'
        jobs.append({'name': name, 'report': row['report'],
                     'scenario': relative_reference(scene, run),
                     'source_identity': source_identity(report, scene)})
    env_file = (args.env_file or root / '.env').resolve()
    judge = None
    if not args.program_only:
        policy = judge_policy(env_file=env_file)
        judge = load_judge(env_file, policy).public_dict()
    identity = {'source_summary_sha256': sha(run / 'summary.json'), 'scenes': jobs,
                'program_only': args.program_only, 'allow_partial': args.allow_partial, 'judge': judge}
    fingerprint = hashlib.sha256(json.dumps(identity, sort_keys=True, ensure_ascii=False).encode()).hexdigest()
    if args.dry_run:
        print(json.dumps({'scenes': len(jobs), 'judge': judge,
                          'program_only': args.program_only, 'model_calls': 0,
                          'output_created': False}, ensure_ascii=False, indent=2))
        return 0
    if output.exists() and not args.resume:
        parser.error('Output exists; choose a new directory or use --resume')
    if args.resume and not (output / 'registration.json').is_file():
        parser.error('Resume requires an existing scoring registration.json')
    output.mkdir(parents=True, exist_ok=True, mode=0o700)
    # Keep one writer per scoring directory, including while API calls are active.
    import fcntl
    with (output / 'judge.lock').open('a') as lock:
        os.chmod(output / 'judge.lock', 0o600)
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            parser.error('Another judge process owns this output directory')
        registration_path = output / 'registration.json'
        if args.resume:
            if not registration_path.is_file():
                parser.error('Resume requires a saved scoring registration')
            registered = json.loads(registration_path.read_text())
            saved_identity = registered.get('identity', {})
            saved_fingerprint = hashlib.sha256(json.dumps(saved_identity, sort_keys=True, ensure_ascii=False).encode()).hexdigest()
            comparable = {key: value for key, value in saved_identity.items()
                          if key not in {'evaluator', 'helper_sha256'}}
            if registered.get('fingerprint') != saved_fingerprint or comparable != identity:
                parser.error('Resume requires identical evidence and judge configuration; use a new output directory')
            # Historical receipts keep their original identity. Only retired
            # source-code metadata is excluded from the compatibility check.
            fingerprint = saved_fingerprint
        else:
            save(registration_path, {'protocol': 'osnative.pool_score.v1',
                                    'fingerprint': fingerprint, 'identity': identity})
        summary_path = output / 'summary.json'
        completed = {}
        reapply_scores = set()
        # Verify every cached scene before any paid call. Independent receipts
        # allow a deleted or stale aggregate to be rebuilt without rejudging.
        old = None
        if args.resume:
            has_checkpoints = (output / 'checkpoints').is_dir()
            for job in jobs:
                checkpoint = output / 'checkpoints' / (job['name'] + '.json')
                try:
                    if checkpoint.is_file():
                        receipt = validate_artifact(checkpoint)
                        if receipt.get('fingerprint') != fingerprint or receipt['scene']['name'] != job['name']:
                            raise ValueError('Scoring checkpoint belongs to another run: ' + job['name'])
                        previous = receipt['scene']
                    else:
                        if old is None:
                            try:
                                old = json.loads(summary_path.read_text()) if summary_path.is_file() else {'scenes': []}
                                if not isinstance(old, dict) or not isinstance(old.get('scenes'), list):
                                    raise ValueError('Invalid legacy scoring summary')
                            except ValueError:
                                if not has_checkpoints:
                                    raise
                                old = {'scenes': []}
                        previous = next((row for row in old['scenes'] if row['name'] == job['name']), None)
                    if previous:
                        checked = verified_scene(output, previous, job)
                        summary = json.loads(inside_reference(output, checked['score_summary']).read_text())
                        if summary.get('protocol') == 'osnativeworld.scene_score.v1':
                            current = current_program_identity(inside_reference(run, job['report']),
                                                               inside_reference(run, job['scenario']))
                            if checked['verification_identity'].get('evaluation_sha256') != current['evaluation_sha256']:
                                print('Re-evaluating changed scoring conditions: ' + job['name'], flush=True)
                                reapply_scores.add(job['name'])
                            if summary.get('judge') or summary.get('reviews'):
                                # Cached responses are interpreted again by the
                                # current parser and combined with current rules.
                                reapply_scores.add(job['name'])
                        completed[job['name']] = checked
                        save_scene_checkpoint(output, fingerprint, checked)
                except (ValueError, OSError, KeyError, TypeError) as error:
                    parser.error(str(error))
        for job in jobs:
            previous = completed.get(job['name'])
            if previous:
                # Missing optional metrics alone do not repeat requests. Model
                # responses are reapplied from the shared cache when present.
                task_done = previous.get('task_evaluation_complete', previous['status'] == 'complete')
                retry_auxiliary = (args.retry_judge_errors and previous.get('judge_errors', 0)
                                   and previous.get('pending_metric_reviews', 0))
                if task_done and not retry_auxiliary and job['name'] not in reapply_scores:
                    continue
            attempt = 1
            folder = output / 'scores' / job['name'] / f'{attempt:04d}'
            while folder.exists():
                attempt += 1
                folder = folder.with_name(f'{attempt:04d}')
            print(f'Judging {job["name"]}, attempt {attempt}', flush=True)
            api_requests = 0
            for round_index in range(args.judge_retries + 1):
                result = score(inside_reference(run, job['report']), inside_reference(run, job['scenario']),
                               folder, program_only=args.program_only, env_file=env_file,
                               cache_dir=output / 'rubric-cache',
                               retry_errors=args.retry_judge_errors or round_index > 0)
                api_requests += result.get('api_requests', 0)
                summary = inside_reference(folder, result['summary'])
                row = {'name': job['name'], 'score_summary': relative_reference(summary, output),
                       'verification_identity': result['verification_identity'],
                       'artifact_sha256': {relative_reference(path, output): sha(path)
                                           for path in folder.rglob('*') if path.is_file()},
                       'api_requests': (previous or {}).get('api_requests', 0) + api_requests}
                completed[job['name']] = verified_scene(output, row, job)
                save_scene_checkpoint(output, fingerprint, completed[job['name']])
                save(summary_path, pool_summary(jobs, completed, identity, planned_scenes, missing_tasks))
                if not result.get('judge_errors') or round_index == args.judge_retries:
                    break
                print(f'Retrying failed judge checks for {job["name"]}, round {round_index + 1}', flush=True)
                time.sleep(min(5 * (round_index + 1), 30))
        final = pool_summary(jobs, completed, identity, planned_scenes, missing_tasks)
        save(summary_path, final)
        csv_path = output / 'tasks.csv'
        csv_tmp = csv_path.with_name(csv_path.name + '.tmp')
        with csv_tmp.open('w', encoding='utf-8-sig', newline='') as stream:
            os.chmod(csv_tmp, 0o600)
            writer = csv.DictWriter(stream, fieldnames=['scene', 'task_id', 'score', 'evaluation_status'])
            writer.writeheader()
            writer.writerows(final['tasks'])
            stream.flush()
            os.fsync(stream.fileno())
        csv_tmp.replace(csv_path)
        print(json.dumps({'summary': str(summary_path), 'tasks_csv': str(output / 'tasks.csv'),
                          **{key: final[key] for key in ('evaluation_complete', 'scoring_complete', 'metrics_complete', 'assessment_complete', 'total_tasks', 'passed', 'failed', 'unresolved_tasks', 'pending_metric_reviews', 'api_requests', 'success_rate')}},
                         ensure_ascii=False, indent=2))
        return 0 if final['scoring_complete'] else 2


if __name__ == '__main__':
    raise SystemExit(main())
