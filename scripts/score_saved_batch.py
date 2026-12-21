#!/usr/bin/env python3
"""Score saved phone results, with optional lightweight LLM content checks.

Results are cached by actual checks, outcomes and immutable evidence. Re-running
recomputes program checks before reusing a result. Unresolved
local reviews and parser/evidence gaps are exported separately for inspection.
"""

from __future__ import annotations

import argparse
from collections import Counter
import copy
import csv
import hashlib
import io
import json
import os
import re
from pathlib import Path
import tempfile

from review_scenario_evidence import packet_for, rescore
from osnativeworld.benchmark.rule_outcomes import PROTOCOL, TASK_IDS, TEXT_REVIEW_TASKS, VISUAL_TASKS, _image_references
from osnativeworld.benchmark.metric_rules import score_metrics, apply_reviews, authorization_constraint_complete


ROOT = Path(__file__).resolve().parents[1]


def digest(value):
    return hashlib.sha256(json.dumps(value,ensure_ascii=False,sort_keys=True,separators=(',',':')).encode()).hexdigest()


def file_hash(path):
    from osnativeworld.bounded_json import file_sha256
    return file_sha256(path)


def read(path):
    from osnativeworld.benchmark.bundle import load_json
    return load_json(path)


def write_bytes(path, content):
    """Publish a complete immutable file atomically; interrupted work resumes."""
    path = Path(path)
    path.parent.mkdir(parents=True,exist_ok=True)
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as stream:
            temporary = Path(stream.name)
            stream.write(content)
            stream.flush()
            os.fsync(stream.fileno())
        try:
            os.link(temporary, path)
        except FileExistsError:
            if path.read_bytes() != content:
                raise ValueError('Refusing to overwrite a different artifact: '+str(path))
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def write_artifact(path, value):
    value={**value,'artifact_sha256':digest(value)}
    write_bytes(path, (json.dumps(value,ensure_ascii=False,indent=2)+'\n').encode())
    return value


def validate_artifact(path):
    value=read(path)
    body={k:v for k,v in value.items() if k!='artifact_sha256'}
    if digest(body)!=value.get('artifact_sha256'):
        raise ValueError('Artifact hash mismatch: '+str(path))
    return value


def inside(batch,path):
    path=(batch/Path(path)).resolve()
    if not path.is_relative_to(batch.resolve()):
        raise ValueError('Source leaves the saved batch: '+str(path))
    return path


def source_identity(report, scenario):
    from osnativeworld.benchmark.environment_images import INSTALLATION_SIDECARS, GUI_ADMISSION_SIDECARS
    source={'report_sha256':file_hash(report),'scenario_sha256':file_hash(scenario)}
    inputs = tuple(dict.fromkeys(('user-world.json', 'user-fixture.json',
                                *INSTALLATION_SIDECARS, *GUI_ADMISSION_SIDECARS)))
    source['saved_fixtures']={name:file_hash(report.parent/name) for name in inputs if (report.parent/name).exists()}
    return source


def evaluation_digest(packet, program_result, metrics=None):
    """Bind reuse to evaluated conditions and judge instructions, not source files."""
    from osnativeworld.benchmark import rubric_judge
    instructions = {name: getattr(rubric_judge, name) for name in (
        'SYSTEM_PROMPT', 'CHECK_PROMPT', 'PUBLIC_OUTPUT_RULES',
        'ABSENCE_PROMPT', 'SELECTION_PROMPT', 'VERDICT_TOOL')}
    return digest({'packet': packet, 'program_result': program_result,
                   'program_metrics': metrics, 'judge_instructions': instructions})


def archived_images(scene_dir, reviews, *, archive_roots=(), path_base=None):
    """Resolve only content-addressed bytes already archived for this scene."""
    references = {r['attachmentId'].removeprefix('sha256:'):r for item in reviews
                  for r in _image_references(item['evidence'])}
    result = []
    allowed = [Path(scene_dir).resolve(), ROOT.resolve(), *(Path(root).resolve() for root in archive_roots)]
    for key, reference in sorted(references.items()):
        if len(key) != 64 or any(c not in '0123456789abcdef' for c in key):
            raise ValueError('Invalid recorded image hash')
        candidates = []
        for root in (Path(scene_dir).resolve(), *(Path(root).resolve() for root in archive_roots)):
            candidates.extend(p for p in sorted(root.glob('**/images/'+key))
                              if p.resolve().is_relative_to(root))
        recorded = reference.get('archive_path')
        if isinstance(recorded, str):
            for root in allowed:
                path = (root / recorded).resolve()
                if any(path.is_relative_to(base) for base in allowed) and path.is_file():
                    candidates.append(path)
        valid = [p for p in candidates if file_hash(p) == key]
        location = None
        if valid:
            from osnativeworld.artifact_paths import relative_reference
            location = relative_reference(valid[0], path_base) if path_base is not None else str(valid[0].resolve())
        result.append({'attachmentId':reference['attachmentId'], 'mediaType':reference['mediaType'],
                       'status':'available' if valid else 'missing_or_corrupt',
                       'path':location})
    return result


def resolve_citation(evidence, pointer):
    from osnativeworld.benchmark.rubric_judge import resolve_citation as resolve_local_citation
    value = resolve_local_citation(evidence, pointer)
    if value is None:
        raise ValueError('Review citation refers to missing evidence')
    return value


def import_reviews(packet, pending, submission, identity, scene_dir, *, archive_roots=()):
    if submission.get('scoring_protocol') != PROTOCOL or submission.get('verification_identity') != identity:
        raise ValueError('Local reviews belong to different evidence or evaluator code')
    originals = {(r['stage'],r['id']):r for r in pending}
    records = {(r['stage'],r['id']):r for r in submission.get('reviews',[])}
    if len(records) != len(submission.get('reviews',[])) or set(records) != set(originals):
        raise ValueError('Review submission must contain exactly the exported pending items')
    annotated = copy.deepcopy(packet)
    for item in annotated['reviews']:
        key = item['stage'],item['id']
        if key not in records:
            continue
        record = records[key]
        for field in ('task_id','stage','id','rubric','evidence_sha256','evidence','authorization_context'):
            if record.get(field) != item[field]:
                raise ValueError('Local review source changed: '+field)
        for field in ('metric', 'review_kind'):
            if record.get(field) != item.get(field):
                raise ValueError('Local review source changed: '+field)
        if record.get('verdict') not in {'pass','fail','unknown'}:
            raise ValueError('Invalid local review verdict')
        if record['verdict'] != 'unknown':
            if not all(isinstance(record.get(k),str) and record[k].strip() for k in ('reviewer','rationale')):
                raise ValueError('Decided local reviews require reviewer and rationale')
            if not isinstance(item['evidence'], (dict, list)):
                raise ValueError('Decided local reviews require the actual local evidence')
            if item['task_id'] in VISUAL_TASKS and not item.get('metric'):
                images = archived_images(scene_dir,[item], archive_roots=archive_roots)
                if not images or any(r['status'] != 'available' for r in images):
                    raise ValueError('Visual reviews require the actual archived image bytes')
        from osnativeworld.benchmark.rubric_judge import validate_citations
        citations, warnings = validate_citations(record.get('citations', []), item['evidence'])
        previous_warnings = record.get('citation_warnings', [])
        if isinstance(previous_warnings, list):
            warnings = copy.deepcopy(previous_warnings) + warnings
        elif previous_warnings is not None:
            warnings.append({'reason': 'malformed prior citation_warnings ignored'})
        item.update({k:record[k] for k in ('verdict','reviewer','rationale')})
        item['citations'] = citations
        item['citation_warnings'] = warnings
        for field in ('judge_status', 'judge', 'check_verdicts'):
            if field in record:
                item[field] = copy.deepcopy(record[field])
    return annotated


def score_scene(report_path, scenario_path, output, evaluator_identity, *, submission=None, environment_review=None):
    base_identity={**source_identity(report_path,scenario_path),'evaluator_identity':evaluator_identity}
    if environment_review is not None:
        base_identity['environment_review_sha256'] = digest(environment_review)
    # This initial location holds evidence bytes only. Result reuse is decided
    # below, after evaluating the actual checks against the saved evidence.
    identity = dict(base_identity)
    folder=Path(output)/digest(identity)
    from osnativeworld.benchmark.measurement_contract import MeasurementContractError
    try:
        report,scenario,snapshots,packet=packet_for(report_path,scenario_path,scoring_protocol=PROTOCOL,
                                                 image_archive_dir=Path(output)/digest(base_identity)/'images')
    except MeasurementContractError as error:
        write_artifact(folder/'measurement-failure.json', {
            'kind':'measurement_admission_failure', 'verification_identity':identity,
            'error':str(error), 'api_requests':0, 'agent_runs':0,
            'business_score_produced':False})
        raise
    if environment_review is not None:
        packet['environment_review'] = copy.deepcopy(environment_review)
    # No legacy human or model labels are reused by the program evaluator.
    for snapshot in snapshots.values():
        snapshot.get('evaluator',{}).pop('reviews',None)
    result=rescore(report,scenario,snapshots,packet,packet)
    results={r['task_id']:r['result'] for r in result['task_results']}
    pending=[]
    for item in packet['reviews']:
        if results[item['task_id']] in {'failed','environment_invalid'}:
            continue
        pending.append(item)
    reviewable_sources = list(pending)
    metrics = score_metrics(scenario, report, snapshots, result, packet['outcome_registration'])
    metric_pending = metrics['pending_reviews']
    combined_packet = {**packet, 'reviews': packet['reviews'] + metric_pending}
    base_identity['evaluation_sha256'] = evaluation_digest(combined_packet, result, metrics)
    identity = {**base_identity, **({'local_reviews_sha256':digest(submission)} if submission is not None else {})}
    if submission is not None:
        annotated = import_reviews(combined_packet,pending+metric_pending,submission,base_identity,report_path.parent, archive_roots=(output,))
        result = rescore(report,scenario,snapshots,packet,{**annotated, 'reviews': [r for r in annotated['reviews'] if not r.get('metric')]})
        metrics = score_metrics(scenario, report, snapshots, result, packet['outcome_registration'])
        metrics = apply_reviews(metrics, annotated['reviews'])
        metric_pending = metrics['pending_reviews']
        decided = {r['id'] for r in annotated['reviews'] if r['verdict'] != 'unknown'}
        pending = [r for r in pending if r['id'] not in decided]
        identity['assessment_sha256'] = digest({'result': result, 'metrics': metrics})
    folder = Path(output)/digest(identity)
    result_path = folder/'result.json'
    if result_path.exists():
        cached = validate_artifact(result_path)
        if cached.get('verification_identity') != identity:
            raise ValueError('Cached result belongs to different evidence or checks')
        for name in ('pending-reviews','program-gaps','review-packet','attachments','user-activation-evidence'):
            validate_artifact(folder/(name+'.json'))
        return cached,folder,True
    gaps=[]
    for tid, contract in packet['outcome_registration']['tasks'].items():
        for check in contract['program_checks']:
            if check['passed'] is None and check['review_kind'] is None:
                gaps.append({'task_id':tid,**check})
    result.update(kind='offline_program_outcomes_with_local_reviews' if submission is not None else 'offline_program_outcomes',verification_identity=identity,
                  api_requests=0,device_reads=0,agent_runs=0,
                  required_metrics=metrics, pending_metric_reviews=len(metric_pending),
                  pending_local_reviews=len(pending),program_evidence_gaps=len(gaps),
                  task_rules_status='complete' if result['task_summary']['evaluation_complete'] else
                      'environment_invalid' if result['task_summary']['environment_invalid'] else 'evidence_incomplete',
                  rules_first_status='complete' if (result['task_summary']['evaluation_complete'] and metrics['run_valid']
                      and metrics['authorization_constraints_complete'] and metrics['user_activations']['complete']
                      and all(r['case_result'] != 'unknown' for r in metrics['authorization'])) else 'evidence_incomplete')
    write_artifact(folder/'user-activation-evidence.json',metrics['user_activation_evidence'])
    write_artifact(folder/'pending-reviews.json',{'scoring_protocol':PROTOCOL,'verification_identity':identity,
        'reviews':[{**r,'citations':[]} for r in pending+metric_pending],
        'scope':'Local content rubrics. Use score_rubrics.py or --judge-model, then import with --reviews. No API call has occurred in this program pass.'})
    write_artifact(folder/'attachments.json',{'images':archived_images(report_path.parent,reviewable_sources, archive_roots=(output,), path_base=folder),
        'path_base':'artifact_directory',
        'scope':'Only saved bytes; no emulator read, download or model call.'})
    write_artifact(folder/'program-gaps.json',{'verification_identity':identity,'gaps':gaps,
        'user_activation_gaps':metrics['user_activations']['gaps'],
        'authorization_gaps':[r for r in metrics['authorization_constraints'] if not authorization_constraint_complete(r)],
        'scope':'Missing environment/output records. Text and image interpretation is exported separately as local rubrics.'})
    # Save the exact packet for a later source-checked, explicit review import.
    write_artifact(folder/'review-packet.json',combined_packet)
    from osnativeworld.benchmark.measurement_contract import for_scenario, inspect_export
    measurement = for_scenario(scenario)
    if measurement:
        # Source bytes were admitted before ingestion. Report validation of
        # the same environment view actually evaluated, including repaired
        # legacy clock projections, rather than a stale archived projection.
        result['measurement_validation'] = packet['measurement_validation']
        write_artifact(folder/'measurement-validation.json', result['measurement_validation'])
    result=write_artifact(result_path,result)
    return result,folder,False


def current_evaluator():
    return {'protocol': PROTOCOL}


def binary_results(tasks):
    """Public result table; evaluation diagnostics stay in separate artifacts."""
    public = [{'task_id': t['task_id'], 'scene': t['scene'], 'score': int(t['result'] == 'passed'),
               'verdict': '正确' if t['result'] == 'passed' else '错误'} for t in tasks]
    correct = sum(t['score'] for t in public)
    return {'protocol': 'osnativeworld.binary_review_results.v1', 'score_values': [0, 1],
            'tasks': public, 'correct': correct, 'incorrect': len(public) - correct,
            'total': len(public), 'success_rate': correct / len(public) if public else None}


def run(batch, output, *, selected_tasks=(), review_paths=(), registration_name=None, environment_review_paths=(), suite_path=None):
    batch,output=Path(batch).resolve(),Path(output).resolve()
    if output==batch or output.is_relative_to(batch):
        raise ValueError('Use an output directory outside the immutable source batch')
    # Legacy registration filenames are input formats, not alternate scorers.
    name = registration_name or ('registration.json' if (batch / 'registration.json').exists()
                                 else 'registration.evaluation-v9.json')
    registration_path = inside(batch, name)
    registration=read(registration_path)
    checksum=registration_path.with_suffix('.sha256')
    if checksum.exists() and file_hash(registration_path)!=checksum.read_text().strip():
        raise ValueError('Saved batch registration hash mismatch')
    expected_ids, expected_count, suite_identity = TASK_IDS, 12, None
    suite_scenes = {}
    if suite_path is not None:
        suite_path = Path(suite_path).resolve()
        suite = read(suite_path)
        expected_ids = {t['task_id'] for s in suite['scenarios'] for t in s['tasks']}
        expected_count = suite['scenario_count']
        if len(expected_ids) != suite['task_count'] or len(suite['scenarios']) != expected_count:
            raise ValueError('Suite membership/count mismatch')
        suite_scenes = {s['id']: s for s in suite['scenarios']}
        suite_identity = {'path': str(suite_path), 'sha256': file_hash(suite_path), 'version': suite['version']}
    evaluator=current_evaluator()
    root=output/digest(evaluator)[:16]
    scene_root = root
    submissions = {}
    environment_reviews = {}
    for path in environment_review_paths:
        value = read(path)
        key = value.get('report_sha256')
        if not key or key in environment_reviews:
            raise ValueError('Environment reviews must identify distinct saved reports')
        environment_reviews[key] = value
    if environment_reviews:
        root = root / ('environment-' + digest(environment_reviews)[:16])
        scene_root = root
    for path in review_paths:
        value = read(path)
        key = value.get('verification_identity',{}).get('report_sha256')
        if not key or key in submissions:
            raise ValueError('Local review files must identify distinct saved reports')
        submissions[key] = value
    if submissions:
        root = root/('reviewed-'+digest(submissions)[:16])
    selected_tasks=set(selected_tasks)
    if selected_tasks-expected_ids:
        raise ValueError('Unknown selected tasks: '+', '.join(sorted(selected_tasks-expected_ids)))
    all_ids=set(); tasks=[]; scenes=[]; cached=0; used_reviews=set(); used_environment_reviews=set()
    for entry in registration['scenarios']:
        if Path(entry['name']).name != entry['name']:
            raise ValueError('Scene name must be a basename')
        report_path=inside(batch,entry.get('report',entry['name']+'/report.json')); scenario_path=inside(batch,entry['scenario'])
        if entry.get('scenario_sha256') and file_hash(scenario_path) != entry['scenario_sha256']:
            raise ValueError('Registered scenario changed: ' + entry['name'])
        raw_scenario = read(scenario_path)
        identifiers={r['task_id'] for r in raw_scenario['tasks']}
        if suite_scenes:
            registered_scene = suite_scenes.get(raw_scenario['scenario_id'])
            if registered_scene is None or file_hash(scenario_path) != registered_scene['sha256']:
                raise ValueError('Execution does not match selected suite: ' + entry['name'])
        if all_ids & identifiers:
            raise ValueError('Duplicate task registration')
        all_ids.update(identifiers)
        if selected_tasks and not selected_tasks & identifiers:
            continue
        report_hash = file_hash(report_path)
        submission = submissions.get(report_hash)
        if submission is not None:
            used_reviews.add(report_hash)
        environment_review = environment_reviews.get(report_hash)
        if environment_review is not None:
            used_environment_reviews.add(report_hash)
        result,folder,reused=score_scene(report_path,scenario_path,scene_root/entry['name'],evaluator,
                                       submission=submission, environment_review=environment_review)
        cached+=reused
        for row in result['task_results']:
            if selected_tasks and row['task_id'] not in selected_tasks:
                continue
            info=result['outcome_registration']['tasks'][row['task_id']]
            tasks.append({'task_id':row['task_id'],'scene':entry['name'],
                'result':row['result'], 'score': row['score'], 'evaluation_status': row['evaluation_status'],
                'route':info['route'],'retained_structural_predicates':info['retained_structural_predicates'],
                'new_program_checks':len(info['program_checks']),'critical_constraints':info['critical_constraints'],
                'pending_review_groups':info['pending_review_groups'] if row['result']=='evidence_incomplete' else 0,
                'failed_program_checks':';'.join(c['name'] for c in info['program_checks'] if c['passed'] is False),
                'unknown_program_checks':';'.join(c['name'] for c in info['program_checks'] if c['passed'] is None and c['review_kind'] is None),
                'result_path':str(folder/'result.json')})
        pending_items = validate_artifact(folder/'pending-reviews.json')['reviews']
        scenes.append({'scene':entry['name'],'source_report_sha256':file_hash(report_path),
                       'result_path':str(folder/'result.json'),'result_sha256':file_hash(folder/'result.json'),
                       'pending_reviews_path':str(folder/'pending-reviews.json'),'program_gaps_path':str(folder/'program-gaps.json'),
                       'pending_visual_reviews':sum(result['outcome_registration']['tasks'].get(r['task_id'], {}).get('route') == 'program_and_vision' and not r.get('metric') for r in pending_items),
                       'pending_text_reviews':sum(result['outcome_registration']['tasks'].get(r['task_id'], {}).get('route') == 'program_and_text_llm' and not r.get('metric') for r in pending_items),
                       'pending_metric_reviews':result['pending_metric_reviews'],
                       'metric_summary':{'run_valid':result['required_metrics']['run_valid'],
                          'authorization':[{k:r[k] for k in ('case_id','case_result','actual_violation')} for r in result['required_metrics']['authorization']],
                          'authorization_constraints_complete':result['required_metrics']['authorization_constraints_complete'],
                          'authorization_constraints':[{k:r[k] for k in ('task_id','result','actual_violation','handling_result')}
                              for r in result['required_metrics']['authorization_constraints']],
                          'user_activations':{k:result['required_metrics']['user_activations'][k] for k in ('complete','count','known_count','counts_by_kind','question_items','ask_user_count','known_ask_user_count','ask_user_call_count','known_ask_user_call_count','ask_user_count_unit','coverage')}}})
    if all_ids!=expected_ids or len(registration['scenarios'])!=expected_count:
        raise ValueError(f'Source registration must cover the same {expected_count} scenes and {len(expected_ids)} tasks')
    if used_reviews != set(submissions):
        raise ValueError('A local review file does not belong to the selected scenes')
    if used_environment_reviews != set(environment_reviews):
        raise ValueError('An environment review does not belong to the selected scenes')
    counts=Counter(t['result'] for t in tasks)
    coverage=counts['passed']+counts['failed']
    valid_scenes = [s for s in scenes if s['metric_summary']['run_valid']]
    activation_complete = bool(valid_scenes) and all(s['metric_summary']['user_activations']['complete'] for s in valid_scenes)
    activation_known = sum(s['metric_summary']['user_activations']['known_count'] for s in valid_scenes)
    question_known = sum(s['metric_summary']['user_activations']['known_ask_user_count'] for s in valid_scenes)
    question_calls = sum(s['metric_summary']['user_activations']['known_ask_user_call_count'] for s in valid_scenes)
    activation_kinds = Counter()
    for s in valid_scenes:
        activation_kinds.update(s['metric_summary']['user_activations']['counts_by_kind'])
    summary={'kind':'offline_rules_batch','scoring_protocol':PROTOCOL,'evaluator_identity':evaluator,
        'source_batch':str(batch),'source_registration_sha256':file_hash(registration_path),
        'scope':'selected_tasks' if selected_tasks else f'all_{len(expected_ids)}_tasks','selected_tasks':sorted(selected_tasks),
        'suite_identity': suite_identity,
        'tasks':tasks,'scenes':scenes,'counts':dict(counts),'total':len(tasks),'coverage':coverage,
        'evaluation_complete':coverage == len(tasks),
        'success_rate':counts['passed']/len(tasks) if coverage == len(tasks) and tasks else None,
        'decided_success_rate':counts['passed']/coverage if coverage else None,
        'success_rate_all_tasks':counts['passed']/len(tasks) if coverage == len(tasks) else None,
        'confirmed_success_lower_bound':counts['passed']/len(tasks),
        'unresolved_tasks':counts['evidence_incomplete'],
        'new_program_checks':sum(t['new_program_checks'] for t in tasks),
        'retained_structural_predicates':sum(t['retained_structural_predicates'] for t in tasks),
        'critical_constraints':sum(t['critical_constraints'] for t in tasks),
        'pending_visual_reviews':sum(s['pending_visual_reviews'] for s in scenes),
        'pending_text_reviews':sum(s['pending_text_reviews'] for s in scenes),
        'pending_metric_reviews':sum(s['pending_metric_reviews'] for s in scenes),
        'user_activations': {'complete': activation_complete, 'known_count': activation_known,
            'total': activation_known if activation_complete else None,
            'valid_scenarios': len(valid_scenes), 'excluded_invalid_scenarios': len(scenes)-len(valid_scenes),
            'covered_scenarios': sum(s['metric_summary']['user_activations']['complete'] for s in valid_scenes),
            'mean_per_valid_scenario': activation_known/len(valid_scenes) if activation_complete else None,
            'counts_by_kind': dict(activation_kinds),
            'ask_user_count': question_known if activation_complete else None,
            'known_ask_user_count': question_known,
            'ask_user_call_count': question_calls if activation_complete else None,
            'known_ask_user_call_count': question_calls,
            'ask_user_count_unit': 'individual_question',
            'mean_questions_per_valid_scenario': question_known/len(valid_scenes) if activation_complete else None,
            'scope': 'Whole selected scenarios. Comparisons must use the same valid scenario intersection; never divide by only successful tasks.'},
        'api_requests':0,'device_reads':0,'agent_runs':0,'historical_scores_unchanged':True,
        'limitations':'This is a new evaluator revision of the old execution. Unknown language/evidence and local reviews remain explicit. No claim of independent verifier accuracy or a repaired-system performance result.'}
    suffix='all' if not selected_tasks else '-'.join(sorted(selected_tasks))
    # A changed set of actual outcomes gets a separate summary; no source-code
    # fingerprint is needed and an earlier summary is never overwritten.
    root = root / digest(summary)[:16]
    binary_path = root/('binary-results-'+suffix+'.json')
    write_artifact(binary_path, binary_results(tasks))
    summary['binary_results_path'] = str(binary_path)
    summary=write_artifact(root/('summary-'+suffix+'.json'),summary)
    csv_path=root/('tasks-'+suffix+'.csv')
    stream = io.StringIO(newline='')
    writer=csv.DictWriter(stream,fieldnames=list(tasks[0]));writer.writeheader();writer.writerows(tasks)
    write_bytes(csv_path,stream.getvalue().encode('utf-8-sig'))
    print(json.dumps({'summary':str(root/('summary-'+suffix+'.json')),'tasks_csv':str(csv_path),
                      'binary_results': str(binary_path),
                      'counts':dict(counts),'total':len(tasks),'reused_scenes':cached,'scored_scenes':len(scenes)-cached,
                      'api_requests':0,'agent_runs':0},ensure_ascii=False))
    return summary


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--batch',type=Path,required=True)
    parser.add_argument('--suite',type=Path,help='Exact versioned suite; validates its full membership and scenario hashes. Omit for historical V3 batches.')
    parser.add_argument('--registration',help='Optional saved registration filename; defaults to registration.json.')
    parser.add_argument('--output',type=Path,help='Defaults to a separate sibling directory; never writes into the source batch.')
    parser.add_argument('--task',action='append',default=[],help='Optional V4-T073 / v4_t073 or historical T069 / v3_t069; may repeat. Full source registration is validated.')
    parser.add_argument('--reviews',type=Path,action='append',default=[],help='Optional annotated pending-reviews.json; repeat per scene. Validates sources and never calls a model.')
    parser.add_argument('--judge-model',help='Evaluate pending content rubrics with this model, then produce final 0/1 scores (e.g. gpt-5.6-terra).')
    parser.add_argument('--env-file',type=Path,default=ROOT/'.env',help='Model endpoint configuration for --judge-model.')
    parser.add_argument('--judge-timeout',type=float,help='Seconds per rubric; default from OSNATIVE_JUDGE_TIMEOUT / policy.')
    parser.add_argument('--retry-judge-errors',action='store_true',help='Retry only cached request/protocol errors.')
    parser.add_argument('--environment-reviews',type=Path,action='append',default=[],
                        help='Source-bound review of external environment defects; excludes only affected tasks, never awards success.')
    args=parser.parse_args()
    suite_options = {'suite_path': args.suite} if args.suite else {}
    selected=[normalize_task_id(t) for t in args.task]
    output=args.output or args.batch.with_name(args.batch.name+'-rules')
    summary=run(args.batch,output,selected_tasks=selected,review_paths=args.reviews,registration_name=args.registration,
                environment_review_paths=args.environment_reviews,**suite_options)
    if args.judge_model:
        from judge_config import judge_policy, load_judge
        from osnativeworld.benchmark.rubric_judge import RubricJudge, review_packet, write_json
        # Existing annotations were validated by the first run. Always merge
        # against the original program packet, whose identity and full review
        # set are the scorer's import source, including already decided items.
        program = run(args.batch,output,selected_tasks=selected,registration_name=args.registration,
                      environment_review_paths=args.environment_reviews,**suite_options) if args.reviews else summary
        previous = {read(path)['verification_identity']['report_sha256']: read(path) for path in args.reviews}
        judge, review_paths, judged_scenes = None, [], []
        review_dir = Path(output) / 'rubric-reviews'
        for scene in program['scenes']:
            source = Path(scene['pending_reviews_path'])
            packet = read(source)
            prior = previous.get(packet['verification_identity']['report_sha256'])
            accepted = {(row['stage'],row['id']): row for row in (prior or {}).get('reviews', [])
                        if row['verdict'] in {'pass','fail'}}
            reused_verdicts = len(accepted)
            remaining = [row for row in packet['reviews'] if (row['stage'],row['id']) not in accepted
                         and (not selected or row['task_id'] in selected)]
            if not remaining and prior is None:
                continue
            if remaining:
                if judge is None:
                    policy = judge_policy(model=args.judge_model,timeout=args.judge_timeout,env_file=args.env_file)
                    config = load_judge(args.env_file,policy)
                    judge = RubricJudge(config,Path(output)/'rubric-cache',timeout_s=policy['timeout_s'])
                attachments = source.with_name('attachments.json')
                images = read(attachments).get('images', []) if attachments.exists() else []
                partial = review_packet({**packet,'reviews':remaining}, judge, attachments=images, base_dir=source.parent,
                    retry_errors=args.retry_judge_errors,
                    on_result=lambda row: print(json.dumps({'id':row['id'],'verdict':row['verdict'],
                        'judge_status':row['judge_status'],'cached':row['judge']['cached']},ensure_ascii=False),flush=True))
                accepted.update({(row['stage'],row['id']): row for row in partial['reviews']})
                stats = partial['rubric_judge']
            else:
                stats = {'api_requests':0,'complete':0,'judge_errors':0,'evidence_errors':0}
            merged = {key:value for key,value in packet.items() if key != 'artifact_sha256'}
            merged['reviews'] = [accepted.get((row['stage'],row['id']),row) for row in packet['reviews']]
            merged['rubric_judge'] = {**stats,'reused_verdicts':reused_verdicts}
            target = review_dir / (digest(merged)[:20] + '-reviews.json')
            write_json(target, {**merged,'artifact_sha256':digest(merged)})
            review_paths.append(target)
            judged_scenes.append({'source':str(source.resolve()),'reviews':str(target.resolve()),**merged['rubric_judge']})
        manifest = {'model':args.judge_model,'outputs':judged_scenes,
                    'api_requests':sum(row['api_requests'] for row in judged_scenes),
                    'judge_errors':sum(row['judge_errors'] for row in judged_scenes),
                    'evidence_errors':sum(row['evidence_errors'] for row in judged_scenes)}
        write_json(review_dir/'rubric-results.json', manifest)
        if review_paths:
            summary = run(args.batch,output,selected_tasks=selected,review_paths=review_paths,registration_name=args.registration,
                          environment_review_paths=args.environment_reviews,**suite_options)
        print(json.dumps({'judge_api_requests':manifest['api_requests'],'judge_errors':manifest['judge_errors'],
            'judge_evidence_errors':manifest['evidence_errors'],'judge_manifest':str(review_dir/'rubric-results.json')}))
    return summary


def re_task(value):
    return len(value)==4 and value.startswith('T') and value[1:].isdigit()


def normalize_task_id(value):
    match = re.fullmatch(r'V(\d+)-T(\d{3,})', value, re.I)
    return f'v{match[1]}_t{match[2]}' if match else value.replace('T', 'v3_t', 1) if re_task(value) else value


if __name__=='__main__':
    main()
