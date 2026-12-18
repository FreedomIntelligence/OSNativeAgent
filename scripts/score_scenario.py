#!/usr/bin/env python3
"""Single-scene scoring: program checks, local rubrics, then final results.

Reads saved evidence only. Never runs a subject, Android, or a human approval step.
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path

from score_saved_batch import current_evaluator, read, score_scene, write_artifact, write_bytes
from judge_config import judge_policy, load_judge
from osnativeworld.artifact_paths import relative_reference

ROOT = Path(__file__).resolve().parents[1]


def score(report, scenario, output, *, program_only=False, env_file=ROOT / '.env', local_reviews=None,
          judge_model=None, judge_timeout=None, judge_base_url=None, cache_dir=None, retry_errors=False):
    if program_only and local_reviews is not None:
        raise ValueError('Choose program-only or imported local reviews, not both')
    report, scenario, output = Path(report).resolve(), Path(scenario).resolve(), Path(output).resolve()
    if output == report.parent or output.is_relative_to(report.parent):
        raise ValueError('Scoring output must be outside the immutable scene directory')
    evaluator = current_evaluator()
    result, folder, _ = score_scene(report, scenario, output / 'results', evaluator)
    packet = read(folder / 'pending-reviews.json')
    api_requests = 0
    judge_errors = 0
    review_file = None
    judge_metadata = None
    if local_reviews is not None:
        # The common importer verifies the current evaluator/source identity,
        # exact pending set, rubric and evidence. Never relabel stale reviews
        # here or silently replace a saved unknown/error with a new paid call.
        import hashlib
        review_bytes = Path(local_reviews).read_bytes()
        review_file = output / 'imported-reviews' / (hashlib.sha256(review_bytes).hexdigest() + '.json')
        write_bytes(review_file, review_bytes)
        result, folder, _ = score_scene(report, scenario, output / 'results', evaluator,
                                        submission=read(review_file))
    elif packet['reviews'] and not program_only:
        from osnativeworld.benchmark.rubric_judge import RubricJudge
        from score_rubrics import score_files
        policy = judge_policy(model=judge_model, timeout=judge_timeout, env_file=env_file)
        config = load_judge(env_file, policy, base_url=judge_base_url)
        judge_metadata = config.public_dict()
        judge_dir = output / 'rubrics' / folder.name
        judge = RubricJudge(config, cache_dir or output / 'rubric-cache', timeout_s=policy['timeout_s'])
        judged = score_files([folder / 'pending-reviews.json'], judge_dir, judge, retry_errors=retry_errors)
        api_requests = judged['api_requests']
        judge_errors = sum(row['judge_errors'] for row in judged['outputs'])
        review_file = Path(judged['outputs'][0]['reviews'])
        result, folder, _ = score_scene(report, scenario, output / 'results', evaluator,
                                        submission=read(review_file))
    complete = result['task_summary']['evaluation_complete']
    metrics_complete = result['rules_first_status'] == 'complete'
    # Task completion is defined by the registered task criteria. Optional
    # diagnostics cannot turn decided task scores into an incomplete run.
    status = 'complete' if complete else 'evaluation_incomplete'
    metrics_status = ('complete' if metrics_complete else
                      'metric_review_pending' if result['pending_metric_reviews'] else
                      'metric_evidence_incomplete')
    summary = {
        'protocol': 'osnativeworld.scene_score.v1',
        'status': status,
        'scoring_complete': complete,
        'task_evaluation_complete': complete,
        'metrics_complete': metrics_complete,
        'metrics_status': metrics_status,
        'assessment_complete': complete and metrics_complete,
        'rules_first_status': result['rules_first_status'],
        'entrypoint': 'scripts/score_scenario.py',
        'verification_identity': result['verification_identity'],
        'path_base': 'score_summary_directory',
        'result': 'result.json',
        'reviews': relative_reference(review_file, folder) if review_file else None,
        'judge': judge_metadata,
        'task_summary': result['task_summary'],
        'user_activations': result['required_metrics']['user_activations'],
        'api_requests': api_requests,
        'judge_errors': judge_errors,
        'tasks': [{'task_id': row['task_id'], 'score': row['score'],
                   'evaluation_status': row['evaluation_status']} for row in result['task_results']],
        'program_evidence_gaps': result['program_evidence_gaps'],
        'pending_local_reviews': result['pending_local_reviews'],
        'pending_metric_reviews': result['pending_metric_reviews'],
        'score_admission': result['score_admission'],
        'agent_runs': 0, 'device_reads': 0,
    }
    # Hash-addressed immutable summaries keep program-only and final states separate.
    summary_path = folder / 'score-summary.json'
    write_artifact(summary_path, summary)
    return {**summary, 'summary': str(summary_path), 'api_requests_this_invocation': api_requests}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--report', type=Path, required=True)
    parser.add_argument('--scenario', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--env-file', type=Path, default=ROOT / '.env')
    parser.add_argument('--judge-model', help='Override OSNATIVE_JUDGE_MODEL / default scoring policy')
    parser.add_argument('--judge-timeout', type=float)
    parser.add_argument('--judge-base-url', help='Offline judge service; key from OSNATIVE_JUDGE_API_KEY')
    parser.add_argument('--cache', type=Path, help='Shared judge cache; valid pass/fail checks are reused')
    parser.add_argument('--retry-judge-errors', action='store_true',
                        help='Retry cached request/protocol errors once; valid pass/fail checks stay cached')
    parser.add_argument('--program-only', action='store_true', help='Export an explicitly incomplete program stage; no model calls')
    parser.add_argument('--local-reviews', type=Path,
                        help='Import source-bound local reviews through the common validator; no judge calls')
    args = parser.parse_args()
    result = score(args.report, args.scenario, args.output,
                   program_only=args.program_only, env_file=args.env_file, local_reviews=args.local_reviews,
                   judge_model=args.judge_model, judge_timeout=args.judge_timeout, judge_base_url=args.judge_base_url,
                   cache_dir=args.cache, retry_errors=args.retry_judge_errors)
    print(json.dumps(result, ensure_ascii=False), flush=True)
    return 0 if result['status'] == 'complete' else 2


if __name__ == '__main__':
    raise SystemExit(main())
