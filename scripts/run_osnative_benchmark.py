#!/usr/bin/env python3
"""Run the OS-native suite, a complete scenario, or a single task."""
from __future__ import annotations
import argparse
from contextlib import nullcontext
import copy
from datetime import datetime, timezone
from dataclasses import replace
import hashlib
import json
import os
import re
from pathlib import Path
import subprocess
import sys
import uuid

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'src'))
from osnativeworld.benchmark import run_osnative_scenario_v2 as runner
from osnativeworld.benchmark.device_lease import BenchmarkDeviceLease
from osnativeworld.benchmark.installation import inspect_benchmark_installation
from osnativeworld.benchmark.measurement_contract import compile_task, for_scenario, validate_entry
from osnativeworld.benchmark.scenario_v2 import ScenarioV2, WorldEventNode, TaskEdge
from osnativeworld.benchmark.ondevice_runtime import OnDeviceRuntime, OnDeviceTrajectoryObserver
from osnativeworld.benchmark.osnative_live import default_runtime_runs_root
from osnativeworld.training_run import capture_marker, build_index
from osnativeworld.artifact_paths import relative_reference

from osnativeworld.benchmark.execution_policy import audit_enabled, validation_policy
from experiment_config import load_experiment, experiment_environment
from osnative_diagnostics import device_failure, execution_failure
from osnative_progress import Progress, ProgressClient, preview

SUITE = ROOT / 'benchmark/suite.json'


def env_file():
    return Path(os.environ.get('OSNATIVE_ENV_FILE') or ROOT / '.env')


def read(path):
    from osnativeworld.benchmark.bundle import load_json
    return load_json(path)


def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def write(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open('x') as stream:
        path.chmod(0o600)
        json.dump(value, stream, indent=2, ensure_ascii=False)
        stream.write('\n')


def select(mode, scene=None, task=None):
    suite = read(SUITE)
    entries = suite['scenarios']
    if mode == 'scene':
        if Path(scene).exists():
            selected = Path(scene).resolve()
            selected = selected / 'scenario.json' if selected.is_dir() else selected
            scene = read(selected)['scenario_id']
            if not any((ROOT / e['path']).resolve() == selected for e in entries):
                raise ValueError('Scene path is not in the current benchmark')
        entries = [e for e in entries if scene in {e['id'], e['id'].removesuffix('_benchmark_v4'), e['registration_id']}]
    elif mode == 'task':
        if Path(task).exists():
            from osnativeworld.benchmark.bundle import raw_json
            selected = Path(task).resolve()
            selected = selected / 'task.json' if selected.is_dir() else selected
            source = raw_json(selected)
            parent = (selected.parent / source['scenario']).resolve()
            if not any((ROOT / e['path']).resolve() == parent for e in entries):
                raise ValueError('Task path is not in the current benchmark')
            if str(selected.relative_to(parent.parent)) not in raw_json(parent)['tasks']:
                raise ValueError('Task file is not registered in its scene')
            task = source['task_id']
        normalized = task.lower().replace('-', '_')
        if normalized.startswith('t'):
            normalized = 'v4_' + normalized
        entries = [e for e in entries if any(t['task_id'] == normalized for t in e['tasks'])]
        task = normalized
    if not entries or (mode != 'all' and len(entries) != 1):
        raise ValueError('Unknown or ambiguous scene/task selector')
    jobs = []
    for entry in entries:
        path = runner.resolve_suite_scenario(SUITE, entry['id'])
        raw = read(path)
        validate_entry(entry, raw)
        scenario = ScenarioV2.from_mapping(raw)
        contract = for_scenario(scenario)
        adaptation = None
        if mode == 'task':
            raw, adaptation = isolate_task(raw, task)
            scenario = debug_scenario(raw, read(path))
            card = next(t for t in entry['tasks'] if t['task_id'] == task)
            task_contract = compile_task(card, raw)
            # Retain original field coverage: unrelated World events still occur.
            contract = {**contract, 'scenario_id': scenario.scenario_id,
                        'task_contracts': [task_contract],
                        'stages': {n.node_id: n.at_ms for n in scenario.timeline},
                        'scope': 'isolated_task_development', 'formal_score_eligible': False}
        jobs.append({'name': task if mode == 'task' else entry['id'].removesuffix('_benchmark_v4'),
                     'source': str(path.relative_to(ROOT)), 'source_sha256': sha(path),
                     'user_fixture': entry['user_fixture_path'], 'user_fixture_sha256': sha(ROOT / entry['user_fixture_path']),
                     'scenario': raw, 'measurement': contract, 'adaptation': adaptation})
    return jobs


def debug_scenario(raw, source):
    original = ScenarioV2.from_mapping(source)
    selected = raw['tasks'][0]['task_id']
    nodes = []
    for node in original.timeline:
        if node.kind == 'user_turn' and node.task_id != selected:
            # An evaluator-only time/capture boundary, with no user delivery,
            # business mutation or new subject prompt.
            node = WorldEventNode(node.node_id, node.at, node.at_ms, node.depends_on,
                                  'distractor', (), (), (TaskEdge(selected, 'distractor'),), 8.0)
        elif node.kind == 'world_event':
            edges = tuple(e for e in node.task_edges if e.task_id == selected)
            node = replace(node, task_edges=edges or (TaskEdge(selected, 'distractor'),))
        nodes.append(node)
    task = next(t for t in original.tasks if t.task_id == selected)
    result = replace(original, scenario_id=raw['scenario_id'], status='candidate', tasks=(task,), timeline=tuple(nodes))
    task = replace(task, expected_dynamicity_depth=result.dynamicity_depth(selected))
    result = replace(result, tasks=(task,))
    result.validate_execution_contract()
    return result


def isolate_task(raw, task_id):
    """Keep original world/capture times, replacing other delegations by silent boundaries."""
    projected = copy.deepcopy(raw)
    projected['protocol'] = 'osnativeworld.benchmark.debug_task.v1'
    projected['scenario_id'] = raw['scenario_id'] + '_debug_' + task_id
    projected['status'] = 'candidate'
    projected['tasks'] = [t for t in projected['tasks'] if t['task_id'] == task_id]
    if len(projected['tasks']) != 1:
        raise ValueError('Task not found')
    removed = []
    timeline = []
    for node in projected['timeline']:
        if node['kind'] == 'user_turn' and node['task_id'] != task_id:
            removed.append(node['id'])
            node = {k: node[k] for k in ('id', 'at', 'depends_on')}
            node['kind'] = 'debug_checkpoint'
        elif node['kind'] == 'world_event':
            node['task_edges'] = [e for e in node['task_edges'] if e['task_id'] == task_id] or [{'task_id': task_id, 'relation': 'distractor'}]
        timeline.append(node)
    projected['timeline'] = timeline
    diagnostic = debug_scenario(projected, raw)
    original_depth = projected['tasks'][0]['expected_dynamicity_depth']
    projected['tasks'][0]['expected_dynamicity_depth'] = diagnostic.tasks[0].expected_dynamicity_depth
    return projected, {'kind': 'isolated_task_development', 'formal_score_eligible': False,
                       'removed_user_turns': sorted(removed), 'initial_state': 'unchanged',
                       'world_events': 'all retained at original times with unchanged payloads',
                       'capture_boundaries': 'other delegations become silent time/readback checkpoints',
                       'dynamicity_depth': {'original': original_depth, 'debug': diagnostic.tasks[0].expected_dynamicity_depth},
                       'cross_task_business_prerequisites': 'not synthesized; may fail without other delegations'}


def job_scenario(job):
    if job['adaptation']:
        return debug_scenario(job['scenario'], read(ROOT / job['source']))
    return ScenarioV2.from_mapping(job['scenario'])


def inspect_current_device(serial):
    # Reproduction uses APKs built on this host, not the original release's
    # byte-for-byte output. The release manifest remains historical provenance.
    return inspect_benchmark_installation(serial=serial)


def execute_job(job, folder, serial, deployment, run_id, expected_model, progress=None, *, turn_timeout_s=1800.0):
    # The launch harness adds RESET admission; only debug mode substitutes its
    # explicitly registered measurement contract. The
    # ordinary runner still creates/owns its live transport, so all APK, user,
    # controller, RESET, health and cleanup gates remain on the live path.
    scene = job_scenario(job)
    original = runner.CalibrationLiveTransport
    def note(label, text, *, phase=False):
        if progress: progress.emit(label, text, phase=phase)

    class LaunchTransport(original):
        def configure_measurement(self, scenario):
            note('准入', '核验场景测量契约', phase=True)
            if job['adaptation'] or job.get('dataset_role') == 'training':
                if scenario.scenario_id != job['scenario']['scenario_id']:
                    raise ValueError('Debug measurement scenario mismatch')
                self._measurement_contract = copy.deepcopy(job['measurement'])
            else:
                super().configure_measurement(scenario)

        def reset(self, initial_scene):
            note('环境', f'开始 RESET：baseline={initial_scene.get("baseline")}，'
                 f'场景 App 配置={list(initial_scene.get("apps", {}))}，时间={initial_scene.get("start_at")}', phase=True)
            super().reset(initial_scene)
            note('环境', 'RESET 返回，读取实际初始状态并校验字段', phase=True)
            # Complete schema readback before the first subject query, including
            # observed empty tables. These files remain evaluator-only.
            write(folder / 'reset-readback.json', self.readback())
            from osnativeworld.benchmark.device_health import inspect_android_health
            health = (inspect_android_health(serial=serial) if audit_enabled()
                      else inspect_current_device(serial))
            write(folder / 'reset-health.json', health)
            if not health['verified']:
                raise ValueError('Android health failed after RESET: ' + device_failure({'android_health': health}) + f'; report: {folder / "reset-health.json"}')
            note('环境', f'初始状态与健康检查通过：{folder / "reset-readback.json"}', phase=True)

        def advance_user_time(self, at_ms):
            nodes = [f'{index + 1}/{len(scene.timeline)} {node.node_id} ({node.kind})'
                     for index, node in enumerate(scene.timeline) if node.at_ms == at_ms]
            note('时间线', f'{" / ".join(nodes) or "Agent 登记的时间边界"}；推进手机时钟至 {at_ms}', phase=True)
            result = super().advance_user_time(at_ms)
            note('时间线', '手机时钟推进完成')
            return result

        def readback(self):
            result = super().readback()
            note('采集', '已读取当前手机状态；任务结果由后续统一评分判定')
            return result

        def inject(self, injections, *, at_ms):
            names = [item.template for item in injections]
            note('环境', f'执行 World 变化 at_ms={at_ms}：{names}', phase=True)
            if job['adaptation'] and not injections:
                self.advance_user_time(at_ms)
                self.receipts.append({'operation': 'debug_checkpoint', 'at_ms': at_ms,
                                      'user_delivery': False, 'business_mutation': False})
                return
            before = len(self.receipts)
            result = super().inject(injections, at_ms=at_ms)
            summary = [{k: row[k] for k in ('operation', 'template', 'status') if k in row}
                       for row in self.receipts[before:]]
            note('环境', f'World 操作返回：{preview(summary)}；继续核验后置条件、等待公开事件', phase=True)
            return result
    runner.CalibrationLiveTransport = LaunchTransport
    try:
        with (OnDeviceRuntime(serial) if deployment == 'ondevice' else nullcontext()) as device:
            from osnativeworld.benchmark.osnative_live import AgentClient
            client = device.client if device else AgentClient()
            if progress: client = ProgressClient(client, progress)
            note('连接', '读取 runtime 状态，核对登记模型', phase=True)
            status = client.status()
            if status.status_code != 200 or status.body.get('runtime', {}).get('model') != expected_model:
                raise ValueError('Runtime model differs from registered OPENAI_MODEL; initialize the requested runtime first')
            from osnativeworld.model_config import runtime_model_env
            expected_surface = runtime_model_env(env_file()).get('OSA_APPFUNCTION_SURFACE', 'all')
            if status.body.get('runtime', {}).get('appfunction_surface', 'all') != expected_surface:
                raise ValueError('Runtime AppFunction surface differs from the experiment; restart the runtime first')
            expected_native = runtime_model_env(env_file()).get('OSA_NATIVE_OPERATIONS', 'on')
            if (status.body.get('runtime', {}).get('native_operations') or {}).get('mode', 'on') != expected_native:
                raise ValueError('Runtime native-operations mode differs from the experiment; restart the runtime first')
            expected_subscriptions = runtime_model_env(env_file()).get('OSA_NATIVE_SUBSCRIPTIONS', 'drop')
            if (status.body.get('runtime', {}).get('native_operations') or {}).get('subscriptions', 'drop') != expected_subscriptions:
                raise ValueError('Runtime native-subscriptions setting differs from the experiment; restart the runtime first')
            expected_events = runtime_model_env(env_file()).get('OSA_EVENT_SOURCES', 'all')
            if (status.body.get('runtime', {}).get('event_sources') or {}).get('mode', 'all') != expected_events:
                raise ValueError('Runtime event-sources setting differs from the experiment; restart the runtime first')
            expected_tasks = runtime_model_env(env_file()).get('OSA_TASK_LAYER', 'on')
            if (status.body.get('runtime', {}).get('task_layer') or {}).get('mode', 'on') != expected_tasks:
                raise ValueError('Runtime task-layer setting differs from the experiment; restart the runtime first')
            if status.body.get('runtime', {}).get('deployment', deployment) != deployment:
                raise ValueError('Runtime deployment differs from the selected experiment')
            from osnativeworld.model_config import runtime_model_env
            expected_cap = runtime_model_env(env_file()).get('OSA_MODEL_MAX_OUTPUT_TOKENS')
            if status.body.get('runtime', {}).get('max_tokens') != (int(expected_cap) if expected_cap is not None else None):
                raise ValueError('Runtime output budget differs from registered configuration; restart the runtime first')
            expected_activation = os.environ.get('OSA_ACTIVATION_MODE', 'standard')
            if status.body.get('runtime', {}).get('activation_mode', 'standard') != expected_activation:
                raise ValueError('Runtime activation mode differs from experiment; restart the runtime with the requested mode')
            if os.environ.get('OSA_RATE_LIMIT_URL') and (
                    status.body.get('runtime', {}).get('request_gate') != os.environ['OSA_RATE_LIMIT_URL']
                    or status.body.get('runtime', {}).get('request_gate_id') != os.environ.get('OSA_RATE_LIMIT_ID')):
                raise ValueError('Runtime does not use this worker pool request gate; start pool with --start-workers')
            note('执行', '进入 OS-native runner：设备/权限检查、Agent 清理、环境初始化', phase=True)
            report = runner.run_osnative_scenario_v2(
                scene, scenario_path=folder / 'scenario.json',
                run_id=run_id, serial=serial, user_world_path=folder / 'user-world.json',
                timeout_s=turn_timeout_s,
                client=client, user_actor_artifact_dir=folder / 'user-actor',
                evidence_dir=folder,
                trajectory=OnDeviceTrajectoryObserver(device.client, runs_root=folder / 'runs') if device else None)
            note('执行', f'runner 已返回：result={report.get("result")}；开始保存与检查报告', phase=True)
            return report
    finally:
        runner.CalibrationLiveTransport = original


def run(jobs, output, *, mode, serial, deployment, scoring, config=None):
    from osnativeworld.benchmark.osnative_live import default_runtime_runs_root
    output.mkdir(parents=True, exist_ok=False)
    with Progress(output / 'progress.jsonl', runs_root=default_runtime_runs_root() if deployment == 'host' else None) as progress:
        progress.emit('目录', f'本次运行：{output.resolve()}；实时记录：{output / "progress.jsonl"}', phase=True)
        try:
            return _run(jobs, output, mode=mode, serial=serial, deployment=deployment, scoring=scoring, progress=progress, config=config)
        except BaseException as exc:
            progress.emit('停止', f'{type(exc).__name__}: {exc}；已生成的记录保留在 {output}')
            raise


def _run(jobs, output, *, mode, serial, deployment, scoring, progress, config=None):
    from osnativeworld.model_config import ModelConfig, runtime_model_env
    from osnativeworld.benchmark.user_simulator import load_user_agent_model_config
    progress.emit('登记', '读取模型配置与场景', phase=True)
    model = getattr(config, 'agent_model', None) or ModelConfig.from_env(dotenv_path=env_file(), environ={}).model
    user_model = getattr(config, 'user_model', None) or load_user_agent_model_config(dotenv_path=env_file(), environ={}).model
    progress.emit('登记', '保存本次模型配置、任务与场景', phase=True)
    if config is not None:
        write(output / 'experiment.json', {**config.public_dict(), 'agent_model': model, 'user_model': user_model})
    is_training = bool(jobs) and all(job.get('dataset_role') == 'training' for job in jobs)
    request_settings = runtime_model_env(env_file())
    registration = {'protocol': 'osnative.benchmark_launch.v1', 'mode': mode,
                    'serial': serial, 'deployment': deployment, 'model': model,
                    'user_model': user_model, 'scoring': scoring,
                    'agent_request_policy': {'max_output_tokens': int(request_settings['OSA_MODEL_MAX_OUTPUT_TOKENS']) if 'OSA_MODEL_MAX_OUTPUT_TOKENS' in request_settings else None},
                    'activation_mode': request_settings['OSA_ACTIVATION_MODE'],
                    'execution_budget': {'turn_hard_timeout_s': getattr(config, 'turn_timeout_s', 1800.0),
                                         'scope': 'one logical Agent turn per Scenario user node'},
                    'validation': 'audit' if audit_enabled() else 'standard',
                    'dataset_role': 'training' if is_training else 'evaluation',
                    'suite_sha256': jobs[0]['suite_sha256'] if is_training else sha(SUITE), 'automatic_retries': 0,
                    'harness_adaptations': ['full_RESET_readback_and_health_before_subject', 'isolated_task_checkpoints_only_in_task_mode'],
                    'jobs': jobs}
    write(output / 'registration.json', registration)
    outcomes = []
    try:
        for job in jobs:
            progress.emit('场景', f'{job["name"]}：{len(job["scenario"]["tasks"])} 个任务，'
                          f'{len(job["scenario"]["timeline"])} 个时间线节点，设备 {serial}', phase=True)
            folder = output / 'scenes' / job['name']
            write(folder / 'scenario.json', job['scenario'])
            write(folder / 'measurement-contract.json', job['measurement'])
            write(folder / 'user-world.json', read(ROOT / job['user_fixture']))
            run_id = 'osr_' + uuid.uuid4().hex
            write(folder / 'attempt.json', {'run_id': run_id, 'started_at': datetime.now(timezone.utc).isoformat(), 'mode': mode})
            progress.emit('设备', '申请设备租约，检查连接与必要 App；深度检查仅在 audit 模式执行', phase=True)
            with BenchmarkDeviceLease.acquire(serial=serial, run_id=run_id, runner='osnative-benchmark'):
                preflight = inspect_current_device(serial)
                write(folder / 'device-before.json', preflight)
                if not preflight['verified']:
                    raise ValueError('Device check failed before RESET: ' + device_failure(preflight) + f'; report: {folder / "device-before.json"}')
                progress.emit('设备', f'执行前检查通过：{folder / "device-before.json"}')
                ledger_marker = (capture_marker(default_runtime_runs_root() / '_requests' / 'model-http.jsonl')
                                 if deployment == 'host' else None)
                report = execute_job(job, folder, serial, deployment, run_id, model, progress=progress,
                                     turn_timeout_s=getattr(config, 'turn_timeout_s', 1800.0))
                write(folder / 'report.json', report)
                try:
                    training_index = build_index(
                        report, folder / 'report.json', folder / 'scenario.json', ledger_marker,
                        deployment=deployment)
                except (OSError, ValueError, TypeError):
                    training_index = {'protocol': 'osnative.training_index.v1', 'status': 'unavailable',
                                      'run_id': run_id, 'scenario_id': report.get('scenario_id'),
                                      'reason': 'index_capture_failed', 'calls': []}
                try:
                    write(folder / 'training-index.json', training_index)
                except OSError:
                    progress.emit('记录', '调用索引未保存；原始模型记录与评测继续')
                progress.emit('报告', f'执行报告已保存：{folder / "report.json"}；检查执行后设备健康', phase=True)
                after = inspect_current_device(serial)
                write(folder / 'device-after.json', after)
            failure = execution_failure(report, after)
            valid = not failure
            row = {'name': job['name'], 'report': relative_reference(folder / 'report.json', output), 'execution_valid': bool(valid),
                   'formal_score_eligible': mode != 'task' and job.get('dataset_role') != 'training', 'score_status': 'not_requested',
                   'dataset_role': job.get('dataset_role', 'evaluation'), 'split_group': job.get('split_group', job['name'])}
            outcomes.append(row)
            if not valid:
                raise ValueError(f'{failure}; report: {folder / "report.json"}; remaining scenes not scheduled')
            if mode == 'task':
                row['score_status'] = 'debug_only_unscored'
            elif scoring != 'none':
                progress.emit('评分', f'开始统一评分（{scoring}）；必要的局部裁判可能需要等待', phase=True)
                if job.get('dataset_role') == 'training':
                    from osnativeworld.training_score import score_training
                    scored = score_training(folder / 'report.json', folder / 'scenario.json', output / 'scores' / job['name'], measurement=job['measurement'])
                else:
                    from score_scenario import score
                    scored = score(folder / 'report.json', folder / 'scenario.json', output / 'scores' / job['name'], program_only=scoring == 'program-only',
                                   judge_model=getattr(config, 'judge_model', None), judge_timeout=getattr(config, 'judge_timeout', None),
                                   judge_base_url=getattr(config, 'judge_base_url', None))
                row['score_status'] = scored['status']
                row['score_summary'] = relative_reference(scored['summary'], output)
            progress.emit('完成', f'{job["name"]} 执行及所选评分流程返回；结果：{row}', phase=True)
            print(json.dumps(row, ensure_ascii=False), flush=True)
    except BaseException as exc:
        write(output / 'failure.json', {'error': f'{type(exc).__name__}: {exc}', 'completed': outcomes,
                                      'automatic_retry': False})
        raise
    finally:
        write(output / 'summary.json', {'mode': mode, 'path_base': 'run_directory', 'dataset_role': 'training' if is_training else 'evaluation',
                                       'scenes': outcomes, 'planned_scenes': len(jobs)})
    return outcomes


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['all', 'scene', 'task'])
    parser.add_argument('selector', nargs='?', help='Scene name or task ID (T025 / V4-T025 / v4_t025)')
    parser.add_argument('--config', type=Path, help='Experiment JSON; default: experiments/default.json')
    parser.add_argument('--serial')
    parser.add_argument('--deployment', choices=['host', 'ondevice'])
    parser.add_argument('--model', dest='agent_model', help='Agent model; start runtime with matching configuration first')
    parser.add_argument('--user-model')
    parser.add_argument('--judge-model')
    parser.add_argument('--judge-timeout', type=float)
    parser.add_argument('--turn-timeout', dest='turn_timeout_s', type=float,
                        help='Hard deadline in seconds per logical Agent turn; default 1800. Record budget changes separately.')
    parser.add_argument('--judge-base-url')
    parser.add_argument('--training-suite', type=Path, help='Registered training suite (all/scene modes only)')
    parser.add_argument('--validation', choices=['standard', 'audit'])
    parser.add_argument('--activation-mode', choices=['standard', 'rolling'])
    parser.add_argument('--output', type=Path)
    parser.add_argument('--dry-run', action='store_true', help='Print experiment and selected tasks; no Android/model calls')
    parser.add_argument('--scoring', choices=['full', 'program-only', 'none'])
    args = parser.parse_args(argv)
    if (args.mode == 'all') != (args.selector is None):
        parser.error('all has no selector; scene/task require one selector')
    config = load_experiment(args.config, serial=args.serial, deployment=args.deployment,
                             agent_model=args.agent_model, user_model=args.user_model,
                              judge_model=args.judge_model, judge_timeout=args.judge_timeout, judge_base_url=args.judge_base_url,
                              turn_timeout_s=args.turn_timeout_s,
                              activation_mode=args.activation_mode,
                             validation=args.validation, scoring='none' if args.mode == 'task' else args.scoring)
    with experiment_environment(config):
        if args.training_suite:
            if args.mode == 'task':
                parser.error('Training collection schedules complete scenes; use all/scene')
            from osnativeworld.training_suite import select_training
            jobs = select_training(args.training_suite, [args.selector] if args.selector else None)
        else:
            jobs = select(args.mode, scene=args.selector, task=args.selector)
        if args.dry_run:
            print(json.dumps({'mode': args.mode, 'serial': config.serial, 'model_calls': 0,
                              'experiment': config.public_dict(),
                              'jobs': [{'name': j['name'], 'tasks': [t['task_id'] for t in j['scenario']['tasks']],
                                        'timeline_nodes': len(j['scenario']['timeline']), 'adaptation': j['adaptation']} for j in jobs]}, ensure_ascii=False, indent=2))
            return 0
        output = args.output or config.output_directory() / ('osnative-' + args.mode + '-' + datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ'))
        run(jobs, output.resolve(), mode=args.mode, serial=config.serial, deployment=config.deployment,
            scoring=config.scoring, config=config)
    return 0


if __name__ == '__main__':
    try:
        raise SystemExit(main())
    except (ValueError, OSError, RuntimeError, subprocess.SubprocessError) as exc:
        raise SystemExit(f'ERROR: {exc}') from exc
