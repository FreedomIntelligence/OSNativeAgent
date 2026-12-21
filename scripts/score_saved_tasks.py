#!/usr/bin/env python3
"""Re-evaluate explicitly declared later tasks from immutable historical evidence.

This does not admit an entire run or compute whole-run metrics. The normal
score_saved_batch capture gate remains mandatory for full-run evaluation.
"""
import argparse
import copy
import json
from pathlib import Path

from review_scenario_evidence import packet_for, rescore
from score_saved_batch import current_evaluator, digest, evaluation_digest, source_identity, write_artifact, validate_artifact
from judge_config import judge_policy, load_judge


def score_tasks(report_path, scenario_path, output, task_ids, *, judge_model=None, env_file=Path('.env'),
                judge_timeout=None, judge_base_url=None):
    policy = judge_policy(model=judge_model, timeout=judge_timeout, env_file=env_file) if judge_model else None
    config = load_judge(env_file, policy, base_url=judge_base_url) if policy else None
    identity = {**source_identity(report_path, scenario_path), 'evaluator_identity':current_evaluator(),
                 'scope':'saved_tasks_only', 'task_ids':sorted(set(task_ids)), 'judge_model':judge_model,
                 'judge':config.public_dict() if config else None}
    report, scenario, snapshots, packet = packet_for(report_path, scenario_path, saved_task_scope=task_ids)
    for snapshot in snapshots.values():
        snapshot.get('evaluator', {}).pop('reviews', None)
    program = rescore(report, scenario, snapshots, packet, packet)
    identity['evaluation_sha256'] = evaluation_digest(packet, program)
    packet['verification_identity'] = identity
    cache_folder = Path(output)/digest(identity)/'rubric-cache'
    failed = {t['task_id'] for t in program['task_results'] if t['result'] in {'failed','environment_invalid'}}
    pending = [r for r in packet['reviews'] if r['task_id'] not in failed]
    annotated = copy.deepcopy(packet)
    calls = 0
    reviewed = None
    if pending and judge_model:
        from osnativeworld.benchmark.rubric_judge import RubricJudge, review_packet
        judge = RubricJudge(config, cache_folder, timeout_s=policy['timeout_s'])
        reviewed = review_packet({**packet, 'reviews':pending}, judge, base_dir=report_path.parent,
            on_result=lambda r: print(json.dumps({'id':r['id'],'verdict':r['verdict'],
                'judge_status':r['judge_status']},ensure_ascii=False),flush=True))
        records = {(r['stage'],r['id']):r for r in reviewed['reviews']}
        annotated['reviews'] = [records.get((r['stage'],r['id']),r) for r in packet['reviews']]
        calls = reviewed['rubric_judge']['api_requests']
    result = rescore(report, scenario, snapshots, packet, annotated)
    identity = {**identity, 'assessment_sha256':digest(result)}
    folder = Path(output)/digest(identity)
    target = folder/'result.json'
    if target.exists():
        cached = validate_artifact(target)
        if cached['verification_identity'] != identity:
            raise ValueError('Task result belongs to different evidence or checks')
        return cached, folder
    write_artifact(folder/'measurement-validation.json', packet['measurement_validation'])
    write_artifact(folder/'program-result.json', program)
    write_artifact(folder/'review-packet.json', packet)
    if reviewed is not None:
        write_artifact(folder/'local-reviews.json', reviewed)
    result.update(kind='offline_saved_task_rescore', verification_identity=identity,
        measurement_scope=packet['saved_task_scope'], measurement_validation=packet['measurement_validation'],
        full_run_admitted=False, agent_runs=0, device_reads=0, api_requests=calls)
    write_artifact(target,result)
    return result,folder


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--report',type=Path,required=True)
    p.add_argument('--scenario',type=Path,required=True)
    p.add_argument('--output',type=Path,required=True)
    p.add_argument('--task',action='append',required=True)
    p.add_argument('--judge-model')
    p.add_argument('--judge-timeout', type=float)
    p.add_argument('--judge-base-url')
    p.add_argument('--env-file',type=Path,default=Path('.env'))
    args=p.parse_args()
    result,folder=score_tasks(args.report,args.scenario,args.output,args.task,
        judge_model=args.judge_model,env_file=args.env_file,
        judge_timeout=args.judge_timeout,judge_base_url=args.judge_base_url)
    print(json.dumps({'result':str(folder/'result.json'),'summary':result['task_summary'],
                     'api_requests':result['api_requests'],'full_run_admitted':False},ensure_ascii=False))
    return 0 if result['task_summary']['evaluation_complete'] else 1


if __name__=='__main__':
    raise SystemExit(main())
