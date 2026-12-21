#!/usr/bin/env python3
"""Schedule complete scenarios, one isolated runtime per Android emulator."""
from __future__ import annotations

import argparse
from contextlib import nullcontext
from copy import deepcopy
from dataclasses import replace
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import threading

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'src'))
from osnativeworld.artifact_paths import inside_reference
from osnativeworld.worker_queue import SceneExecutionError, digest, run_pool, save
from osnativeworld.request_limit import GateServer, RequestGate
from experiment_config import load_experiment, ExperimentConfig
from run_osnative_benchmark import select


def resume_measurement_jobs(previous_jobs, jobs, *, suite_path=None):
    """Compare legacy measurement metadata only after proving the old entry digest.

    Restoring two retired metadata fields must reproduce the saved digest of
    the entire registration, including rubrics and business checks. Returned
    copies are only for comparison, never execution or rewriting saved inputs.
    """
    from osnativeworld.benchmark.bundle import SUITE, load_json
    if [job['name'] for job in previous_jobs] != [job['name'] for job in jobs]:
        return jobs
    entries = None
    compared = deepcopy(jobs)

    def restore_metadata(current, previous):
        for key in ('capabilities_sha256', 'reader_sources_sha256'):
            if key in previous:
                current[key] = deepcopy(previous[key])
            else:
                current.pop(key, None)

    for previous, current in zip(previous_jobs, compared):
        old, new = previous.get('measurement'), current.get('measurement')
        if old == new:
            continue
        if not isinstance(old, dict) or not isinstance(new, dict):
            continue
        if entries is None:
            entries = {entry['id']: entry for entry in load_json(suite_path or SUITE)['scenarios']}
        entry = entries.get(new.get('scenario_id'))
        if entry is None or digest(entry) != new.get('source_sha256'):
            raise ValueError('Resume scenario sources changed; current measurement registration does not match')
        restored = deepcopy(entry)
        old_contracts = {task['task_id']: task for task in old.get('task_contracts', [])}
        new_contracts = {task['task_id']: task for task in new.get('task_contracts', [])}
        task_ids = {task['task_id'] for task in restored['tasks']}
        if (task_ids != old_contracts.keys() or task_ids != new_contracts.keys()
                or len(old_contracts) != len(old.get('task_contracts', []))
                or len(new_contracts) != len(new.get('task_contracts', []))):
            raise ValueError('Resume scenario sources changed; measurement task membership differs')
        for task in restored['tasks']:
            restore_metadata(task['measurement_contract'], old_contracts[task['task_id']])
        if digest(restored) != old.get('source_sha256'):
            raise ValueError('Resume scenario sources changed; legacy measurement registration does not match')
        for task_id, contract in new_contracts.items():
            restore_metadata(contract, old_contracts[task_id])
        new['source_sha256'] = old['source_sha256']
    return compared


def pool_model_environment(env_file=None, *, environ=None):
    """The repository's explicit experiment dotenv wins over inherited defaults."""
    from osnativeworld.model_config import read_dotenv
    environment = dict(os.environ if environ is None else environ)
    def is_model_setting(key):
        return key in {'model', 'OSA_OBSERVATION_MODE', 'OSA_APPFUNCTION_SURFACE', 'OSA_NATIVE_OPERATIONS', 'OSA_NATIVE_SUBSCRIPTIONS', 'OSA_EVENT_SOURCES', 'OSA_TASK_LAYER', 'OSA_ACTIVATION_MODE', 'OSA_INTENT_REVIEW', 'OSNATIVE_TURN_TIMEOUT_S'} or key.startswith((
                'OPENAI_', 'OSA_MODEL_', 'OSNATIVEWORLD_MODEL_',
                'OSNATIVEWORLD_USER_AGENT_', 'USER_AGENT_', 'OSNATIVE_JUDGE_'))
    path = Path(env_file or environment.get('OSNATIVE_ENV_FILE') or ROOT / '.env')
    if path.is_file():
        environment = {key: value for key, value in environment.items() if not is_model_setting(key)}
    for key, value in read_dotenv(path).items():
        if is_model_setting(key):
            environment[key] = value
    return environment


def freeze_model_configuration(config, *, env_file=None, environ=None):
    """Bind effective model settings to resume identity, excluding credentials."""
    from osnativeworld.model_config import runtime_model_env, runtime_model_values
    from osnativeworld.benchmark.user_simulator import (
        load_user_agent_model_config, load_user_agent_fallback_model_config,
    )
    environment = pool_model_environment(env_file, environ=environ)
    raw_timeout = environment.get('OSNATIVE_TURN_TIMEOUT_S')
    if raw_timeout is not None:
        try:
            timeout = float(raw_timeout)
        except (TypeError, ValueError):
            raise ValueError('OSNATIVE_TURN_TIMEOUT_S must be finite and positive') from None
        config = replace(config, turn_timeout_s=timeout).validate()
    if config.agent_model is not None:
        environment['OPENAI_MODEL'] = config.agent_model
    if config.activation_mode != 'standard':
        environment['OSA_ACTIVATION_MODE'] = config.activation_mode
    if config.user_model is not None:
        environment['OSNATIVEWORLD_USER_AGENT_MODEL'] = config.user_model
    env_file = env_file or os.environ.get('OSNATIVE_ENV_FILE') or ROOT / '.env'
    settings = runtime_model_env(env_file, environ=environment)
    user = load_user_agent_model_config(dotenv_path=env_file, environ=environment)
    fallback = load_user_agent_fallback_model_config(user, dotenv_path=env_file, environ=environment)
    for actor in [user, fallback]:
        if actor is not None:
            runtime_model_values({'OPENAI_MODEL': actor.model, 'OPENAI_BASE_URL': actor.base_url,
                                  'OPENAI_API_KEY': actor.api_key,
                                  'OPENAI_API_FORMAT': actor.api_format or 'chat_completions'})
    config = replace(config, agent_model=settings['OSA_MODEL_ID'], user_model=user.model,
                     activation_mode=settings['OSA_ACTIVATION_MODE']).validate()
    fields = {
        'model': 'OSA_MODEL_ID', 'api': 'OSA_MODEL_API', 'base_url': 'OSA_MODEL_BASE_URL',
        'observation_mode': 'OSA_OBSERVATION_MODE', 'input': 'OSA_MODEL_INPUT',
        'activation_mode': 'OSA_ACTIVATION_MODE',
        'intent_review': 'OSA_INTENT_REVIEW',
        'appfunction_surface': 'OSA_APPFUNCTION_SURFACE',
        'max_output_tokens': 'OSA_MODEL_MAX_OUTPUT_TOKENS',
        'reasoning_effort': 'OSA_MODEL_REASONING_EFFORT', 'temperature': 'OSA_MODEL_TEMPERATURE',
    }
    public = {'agent': {key: settings.get(field) for key, field in fields.items()},
              'user': user.public_dict(), 'user_fallback': fallback.public_dict() if fallback else None}
    for key, field in {
        'max_request_retries': 'OSA_MODEL_MAX_RETRIES',
        'first_request_timeout_s': 'OSA_MODEL_FIRST_REQUEST_TIMEOUT_S',
        'retry_request_timeout_s': 'OSA_MODEL_RETRY_REQUEST_TIMEOUT_S',
        'recovery_wait_s': 'OSA_MODEL_RECOVERY_WAIT_S',
    }.items():
        if field in settings:
            public['agent'][key] = int(settings[field])
    for key, field in {'system_role': 'OSA_MODEL_SYSTEM_ROLE', 'max_tokens_field': 'OSA_MODEL_MAX_TOKENS_FIELD'}.items():
        if settings.get(field):  # recorded only when set, so existing resume identities are unchanged
            public['agent'][key] = settings[field]
    if settings.get('OSA_NATIVE_OPERATIONS') == 'off':  # absent means on; older identities are unchanged
        public['agent']['native_operations'] = 'off'
    if settings.get('OSA_NATIVE_SUBSCRIPTIONS') == 'keep':
        public['agent']['native_subscriptions'] = 'keep'
    if settings.get('OSA_EVENT_SOURCES') == 'time':
        public['agent']['event_sources'] = 'time'
    if settings.get('OSA_TASK_LAYER') == 'off':
        public['agent']['task_layer'] = 'off'
    if settings['OSA_APPFUNCTION_SURFACE'] == 'all':
        public['agent'].pop('appfunction_surface')  # Preserve existing unrestricted resume identities.
    if config.activation_mode == 'standard':
        public['agent'].pop('activation_mode')  # Missing in older registrations also means standard.
    public['agent']['turn_timeout_s'] = config.turn_timeout_s
    return config, public, settings


def load_pool(path, output):
    data = json.loads(Path(path).read_text())
    if set(data) - {'protocol', 'experiment', 'workers', 'rate_limit'}:
        raise ValueError('Unknown worker pool settings')
    if data.get('protocol') != 'osnative.worker_pool.v1':
        raise ValueError('Expected osnative.worker_pool.v1')
    experiment_path = data.get('experiment')
    if experiment_path and not Path(experiment_path).is_absolute():
        experiment_path = Path(path).resolve().parent / experiment_path
    config = load_experiment(experiment_path)
    workers = data.get('workers')
    if not isinstance(workers, list) or not workers:
        raise ValueError('Configure at least one worker')
    serials, names, ports, directories, avds, emulator_ports = set(), set(), set(), [], set(), set()
    prepared = []
    for row in workers:
        if set(row) - {'id', 'serial', 'avd', 'link_port', 'client_port', 'state_home', 'trajectory_root', 'training_dir'}:
            raise ValueError('Unknown worker settings')
        name = row.get('id', '')
        import re
        if not isinstance(name, str) or not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9_-]{0,63}', name) or name in names:
            raise ValueError('Worker IDs must be unique simple names')
        names.add(name)
        if row.get('serial') in serials:
            raise ValueError('Each worker must own a different emulator')
        serials.add(row.get('serial'))
        match = re.fullmatch(r'emulator-([0-9]+)', row.get('serial', ''))
        if not match or not 5554 <= int(match[1]) <= 5682 or int(match[1]) % 2:
            raise ValueError('Worker serial must use a valid even emulator port')
        emulator_ports.update({int(match[1]), int(match[1]) + 1})
        if row.get('avd'):
            if row['avd'] in avds:
                raise ValueError('Workers need separate writable AVDs')
            avds.add(row['avd'])
        paths = {}
        for key, leaf in [('state_home', 'state'), ('trajectory_root', 'runs'), ('training_dir', 'training')]:
            value = row.get(key, f'workers/{name}/{leaf}')
            if Path(value).is_absolute():
                raise ValueError('Worker directories must be relative to the pool output')
            resolved = inside_reference(output, value).resolve()
            reserved = {Path(output).resolve() / item for item in ('attempts', 'queue.json', 'summary.json', 'registration.json', 'pool.lock')}
            if any(resolved == item or resolved.is_relative_to(item) or item.is_relative_to(resolved) for item in reserved):
                raise ValueError('Worker directories overlap supervisor artifacts')
            if resolved == Path(output).resolve() or any(resolved == old or resolved.is_relative_to(old) or old.is_relative_to(resolved) for old in directories):
                raise ValueError('Worker state, trajectory and training directories must not overlap')
            directories.append(resolved)
            paths[key] = str(resolved)
        if 'link_port' not in row or 'client_port' not in row:
            raise ValueError('Each worker needs explicit link_port and client_port')
        settings = replace(config, serial=row['serial'], **paths, link_port=row['link_port'], client_port=row['client_port']).validate()
        selected = {settings.link_port, settings.client_port}
        if ports & selected:
            raise ValueError('Runtime ports must be unique across all workers')
        ports.update(selected)
        prepared.append({'id': name, 'avd': row.get('avd'), 'config': settings})
    rate = data.get('rate_limit')
    if ports & emulator_ports:
        raise ValueError('Runtime ports conflict with emulator console/ADB ports')
    if rate is not None:
        if not isinstance(rate, dict) or set(rate) - {'requests_per_minute', 'max_in_flight', 'port'}:
            raise ValueError('Invalid rate_limit settings')
        RequestGate(rate['requests_per_minute'], rate['max_in_flight'])
        port = rate.get('port', 0)
        if isinstance(port, bool) or not isinstance(port, int) or (port != 0 and not 1024 <= port <= 65535) or port in ports | emulator_ports:
            raise ValueError('Request gate port conflicts with a worker or is invalid')
    return data, config, prepared


def reusable_after_user_reply_failure(run_root):
    """Adapter-only classification from saved cleanup and health, never scores."""
    try:
        summary = json.loads((run_root / 'summary.json').read_text())
        rows = summary.get('scenes', [])
        if len(rows) != 1:
            return False
        report_path = inside_reference(run_root, rows[0]['report'])
        from osnativeworld.bounded_json import load_json
        report = load_json(report_path)
        health = json.loads((report_path.parent / 'device-after.json').read_text())
        return (report.get('user_actor_valid') is False
                and str(report.get('user_actor_error', '')).startswith('CommonUserActorError:UserAgentProtocolError:')
                and report.get('cleanup_valid') is True
                and health.get('verified') is True
                and report.get('interrupted') is False
                and report.get('tool_infrastructure_errors') == [])
    except (OSError, ValueError, KeyError, TypeError):
        return False


# Agent terminal codes for a model service that stayed unavailable after the
# runtime's own retries. The Agent made no decision, so the scene may run again.
MODEL_SERVICE_ERRORS = frozenset({'TRANSPORT', 'SERVER', 'TIMEOUT', 'RATE_LIMIT', 'EMPTY_RESPONSE'})
AGENT_TERMINAL = 'ScenarioV2RunnerError:Agent terminal error: '


def expected_minutes(jobs, path=ROOT / 'experiments/scene_durations.json'):
    """Dispatch priority only; never part of the pool identity or scores."""
    try:
        data = json.loads(Path(path).read_text())
    except (OSError, ValueError):
        data = {}
    known, per_node = data.get('minutes', {}), data.get('minutes_per_timeline_node', 4)
    return {job['name']: known.get(job['name'], per_node * len(job['scenario'].get('timeline', [])))
            for job in jobs}


def retryable_after_service_failure(run_root):
    """Adapter-only classification from saved cleanup and health, never scores."""
    try:
        summary = json.loads((run_root / 'summary.json').read_text())
        rows = summary.get('scenes', [])
        if len(rows) != 1:
            return False
        report_path = inside_reference(run_root, rows[0]['report'])
        from osnativeworld.bounded_json import load_json
        report = load_json(report_path)
        health = json.loads((report_path.parent / 'device-after.json').read_text())
        errors = [node['error'] for node in report.get('node_results', []) if node.get('error')]
        codes = {code for error in errors if error.startswith(AGENT_TERMINAL)
                 for code in error.removeprefix(AGENT_TERMINAL).split(',')}
        return (bool(errors) and all(error.startswith(AGENT_TERMINAL) for error in errors)
                and codes <= MODEL_SERVICE_ERRORS
                and report.get('environment_valid') is True
                and report.get('user_actor_valid') is True
                and report.get('cleanup_valid') is True
                and health.get('verified') is True
                and report.get('interrupted') is False
                and report.get('tool_infrastructure_errors') == [])
    except (OSError, ValueError, KeyError, TypeError, AttributeError):
        return False


def execute_child(job, attempt, worker, environment, stop):
    payload = attempt / 'input.json'
    save(payload, {'job': job, 'experiment': worker['config'].public_dict(),
                   'model_configuration': worker.get('model_configuration')})
    env = {**environment, **worker['config'].runtime_environment(), 'OSA_PLUGIN_BUILD': 'never'}
    with (attempt / 'worker.log').open('w') as log:
        (attempt / 'worker.log').chmod(0o600)
        process = subprocess.Popen([sys.executable, str(Path(__file__).resolve()), '--worker-input', str(payload)],
                                   cwd=ROOT, env=env, stdout=log, stderr=subprocess.STDOUT, start_new_session=True)
        while process.poll() is None:
            if stop.wait(.2):
                os.killpg(process.pid, signal.SIGTERM)
                try:
                    process.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    os.killpg(process.pid, signal.SIGKILL)
                    process.wait()
                raise RuntimeError('worker_interrupted')
        if process.returncode:
            retry = retryable_after_service_failure(attempt / 'run')
            raise SceneExecutionError(
                f'worker_exit_{process.returncode}; inspect this attempt worker.log',
                quarantine_worker=not (retry or reusable_after_user_reply_failure(attempt / 'run')),
                retry_scene=retry)
    return attempt / 'run'


def prepare_worker_devices(workers, output, environment, started):
    """Verify every phone before the queue can dispatch any scenario."""
    if any(not worker['avd'] for worker in workers):
        raise ValueError('--start-workers needs a distinct avd for every worker')
    subprocess.run(['node', str(ROOT / 'runtime/node_modules/typescript/bin/tsc'), '-b', 'dsh-osnative/tsconfig.json'], cwd=ROOT / 'runtime', check=True)
    for worker in workers:
        worker_config = Path(output).resolve() / 'workers' / worker['id'] / 'experiment.json'
        readiness = worker_config.parent / 'device-ready.json'
        save(worker_config, worker['config'].public_dict())
        started.append(worker)
        subprocess.run([sys.executable, str(ROOT / 'scripts/start_osnative.py'), '--config', str(worker_config),
                        '--avd', worker['avd'], '--headless', '--restart-runtime',
                        '--app-setup', 'check', '--device-report', str(readiness)], cwd=ROOT,
                       env={**environment, **worker['config'].runtime_environment(), 'OSA_PLUGIN_BUILD': 'never'}, check=True)
        report = json.loads(readiness.read_text())
        if report.get('verified') is not True or report.get('serial') != worker['config'].serial:
            raise ValueError('Worker has no verified device readiness report: ' + worker['id'])
        print('Worker ready: ' + worker['id'] + ' (' + worker['config'].serial + ')', flush=True)
    print('All workers ready; starting scenario scheduling', flush=True)


def stop_managed_runtime(worker):
    """Stop only the runtime started for this worker after releasing its job."""
    config = worker['config']
    if config.deployment == 'ondevice':
        from osnativeworld.benchmark.device_lease import BenchmarkDeviceLease
        from osnativeworld.benchmark.ondevice_runtime import OnDeviceRuntime
        with BenchmarkDeviceLease.acquire(serial=config.serial, run_id='pool-stop-' + worker['id'],
                                          runner='osnative-worker-pool-cleanup'):
            device = OnDeviceRuntime(config.serial)
            device.command('shell', 'su', '0', 'sh', '-s', input=(
                "pkill -f '[p]root.*osnative-runtime/ondevice/start-runtime.sh' || true\n"
                "pkill -f '[n]ode start.mjs' || true\n"))
        return
    path = Path(config.state_home) / 'runtime.pid'
    if not path.is_file():
        return
    pid = int(path.read_text().strip())
    command = Path(f'/proc/{pid}/cmdline').read_bytes()
    if b'start.mjs' in command and Path(f'/proc/{pid}/cwd').resolve() == ROOT / 'runtime':
        os.kill(pid, signal.SIGTERM)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--config', type=Path)
    parser.add_argument('--output', type=Path)
    parser.add_argument('--scene', action='append', help='Select whole scenes; default all')
    parser.add_argument('--training-suite', type=Path, help='Separate training suite; never the 88-task evaluation set')
    parser.add_argument('--resume', action='store_true')
    parser.add_argument('--retry-failed', action='store_true', help='Explicitly rerun failed complete scenes in new attempts')
    parser.add_argument('--auto-retries', type=int, default=2,
                        help='Rerun a scene from RESET after a model-service failure on a healthy phone (default: 2; 0 disables)')
    parser.add_argument('--start-workers', action='store_true', help='Prepare configured distinct AVDs/runtimes before scheduling; stop managed runtimes on exit')
    parser.add_argument('--dry-run', action='store_true')
    parser.add_argument('--worker-input', type=Path, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    if args.worker_input:
        from experiment_config import experiment_environment
        from run_osnative_benchmark import run
        payload = json.loads(args.worker_input.read_text())
        config = ExperimentConfig(**payload['experiment']).validate()
        with experiment_environment(config):
            expected = payload.get('model_configuration')
            if expected is not None:
                _, actual, _ = freeze_model_configuration(config)
                if actual != expected:
                    raise ValueError('Model settings changed after pool registration; start a new experiment')
            run([payload['job']], args.worker_input.parent / 'run', mode='scene', serial=config.serial,
                deployment=config.deployment, scoring=config.scoring, config=config)
        return 0
    if args.config is None or args.output is None:
        parser.error('--config and --output are required')
    if args.retry_failed and not args.resume:
        parser.error('--retry-failed requires --resume')
    if not 0 <= args.auto_retries <= 5:
        parser.error("--auto-retries must be in 0..5")
    data, config, workers = load_pool(args.config, args.output)
    config, model_configuration, request_settings = freeze_model_configuration(config)
    workers = [{**worker,
                'config': replace(worker['config'], agent_model=config.agent_model, user_model=config.user_model,
                                  turn_timeout_s=config.turn_timeout_s, activation_mode=config.activation_mode),
                'model_configuration': model_configuration} for worker in workers]
    if args.training_suite:
        from osnativeworld.training_suite import select_training
        jobs = select_training(args.training_suite, args.scene)
    else:
        jobs = [job for scene in args.scene for job in select('scene', scene=scene)] if args.scene else select('all')
    identity = {'pool': data, 'experiment': config.public_dict(),
                'model_configuration': model_configuration,
                'agent_request_policy': {'max_output_tokens': int(request_settings['OSA_MODEL_MAX_OUTPUT_TOKENS']) if 'OSA_MODEL_MAX_OUTPUT_TOKENS' in request_settings else None,
                                         'scope': 'each osnative-model runtime request'},
                'dataset_role': 'training' if args.training_suite else 'evaluation'}
    if args.dry_run:
        print(json.dumps({'workers': [{**row, 'config': row['config'].public_dict()} for row in workers],
                          'jobs': [{'name': job['name'], 'tasks': len(job['scenario']['tasks'])} for job in jobs],
                          'rate_limit': data.get('rate_limit'), 'model_calls': 0}, ensure_ascii=False, indent=2))
        return 0
    rate = data.get('rate_limit')
    gate = GateServer(rate['requests_per_minute'], rate['max_in_flight'], port=rate.get('port', 0)) if rate else nullcontext()
    started = []
    with gate as controller:
        environment = pool_model_environment()
        # Only this pool's explicit configuration may enable its request gate.
        # Child workers retain the controller environment supplied below.
        for key in ('OSA_RATE_LIMIT_URL', 'OSA_RATE_LIMIT_TOKEN', 'OSA_RATE_LIMIT_ID'):
            environment.pop(key, None)
        environment.update(controller.environment if controller else {})
        def prepare_workers():
            prepare_worker_devices(workers, args.output, environment, started)
        try:
            state = run_pool(jobs, args.output, identity=identity, workers=workers, environment=environment,
                             resume=args.resume, retry_failed=args.retry_failed, execute=execute_child,
                             auto_retries=args.auto_retries, priority=expected_minutes(jobs),
                             prepare=prepare_workers if args.start_workers else None,
                             resume_adapter=resume_measurement_jobs if not args.training_suite else None)
        finally:
            for worker in started:
                try:
                    stop_managed_runtime(worker)
                except (OSError, ValueError, RuntimeError, subprocess.SubprocessError):
                    print('Worker runtime cleanup skipped: ' + worker['id'], file=sys.stderr)
    counts = {status: sum(row['status'] == status for row in state['jobs']) for status in ('complete', 'failed', 'pending', 'interrupted')}
    print(json.dumps(counts, ensure_ascii=False))
    return 0 if counts['complete'] == len(jobs) else 1


if __name__ == '__main__':
    raise SystemExit(main())
