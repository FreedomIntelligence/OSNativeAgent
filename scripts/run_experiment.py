#!/usr/bin/env python3
"""Run one evaluation or SFT experiment in a single local directory."""
from __future__ import annotations

import argparse
from datetime import datetime, timezone
import fcntl
import hashlib
import json
import math
import os
from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(ROOT / 'src'), str(ROOT / 'scripts')]

from run_worker_pool import load_pool, freeze_model_configuration, pool_model_environment
from run_osnative_benchmark import select
from osnativeworld.worker_queue import save


def sha(path):
    digest = hashlib.sha256()
    with Path(path).open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(chunk)
    return digest.hexdigest()


# Emulator console ports run 5554..5682 in steps of two.
MAX_WORKERS = 64


def generated_worker_config(count, purpose):
    """Write the same layout as the 3-worker examples for any worker count.

    The file is deterministic, so an unchanged count keeps the same
    pool_config_sha256 and remains resumable.
    """
    experiment = 'capture.json' if purpose == 'evaluation' else 'training.example.json'
    data = {'protocol': 'osnative.worker_pool.v1', 'experiment': '../' + experiment, 'workers': [
        {'id': f'w{i}', 'serial': f'emulator-{5554 + 2 * i}', 'avd': f'osnative-worker-{i}',
         'link_port': 37537 + 100 * i, 'client_port': 37538 + 100 * i} for i in range(count)]}
    kind = 'workers' if purpose == 'evaluation' else 'workers.training'
    path = ROOT / 'experiments' / 'generated' / f'{kind}.{count}.json'
    text = json.dumps(data, indent=2) + '\n'
    if not path.is_file() or path.read_text() != text:
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text)
    return path


def build_plan(output, *, purpose='evaluation', workers=None, worker_config=None, training_suite=None,
               scenes=None, reasoning='answer', env_file=None):
    output = Path(output).resolve()
    if output.is_relative_to(ROOT) and not output.is_relative_to(ROOT / 'results'):
        raise ValueError('Keep local experiment output under results/, or outside the repository')
    env_file = Path(env_file or os.environ.get('OSNATIVE_ENV_FILE') or ROOT / '.env').resolve()
    if workers is not None and not 1 <= workers <= MAX_WORKERS:
        raise ValueError(f'--workers must be between 1 and {MAX_WORKERS}')
    count = workers or 1
    if worker_config is None and count not in {1, 3}:
        worker_config = generated_worker_config(count, purpose)
    template = ('workers.1.example.json' if count == 1 else 'workers.3.example.json') if purpose == 'evaluation' else (
        'workers.training.example.json' if count == 1 else 'workers.training.3.example.json')
    worker_config = Path(worker_config or ROOT / 'experiments' / template).resolve()
    data, config, prepared = load_pool(worker_config, output / 'capture')
    if workers is not None and len(prepared) != workers:
        raise ValueError('--workers does not match the number of entries in --worker-config')
    config, models, _ = freeze_model_configuration(config, env_file=env_file)
    if purpose == 'evaluation':
        if training_suite:
            raise ValueError('--training-suite applies only to SFT experiments')
        if config.scoring != 'none':
            raise ValueError('Evaluation workflow needs a capture config with scoring=none; scoring is a separate stage')
        jobs = [job for name in scenes for job in select('scene', scene=name)] if scenes else select('all')
        suite_hash = None
    else:
        if not training_suite:
            raise ValueError('SFT experiments require an independent --training-suite; evaluation tasks are excluded')
        if config.scoring == 'none':
            raise ValueError('SFT capture needs program-only scoring so exported records have verified success labels')
        from osnativeworld.training_suite import select_training
        jobs = select_training(training_suite, scenes)
        suite_hash = sha(training_suite)
    capture = [sys.executable, str(ROOT / 'scripts/run_worker_pool.py'), '--config', str(worker_config),
               '--output', str(output / 'capture'), '--start-workers']
    for name in scenes or []:
        capture += ['--scene', name]
    if training_suite:
        capture += ['--training-suite', str(Path(training_suite).resolve())]
    stages = [
        {'name': 'devices', 'command': [sys.executable, str(ROOT / 'scripts/prepare_worker_phones.py'),
            '--config', str(worker_config), '--output', str(output / 'devices')], 'marker': 'devices.json', 'receipt': True},
        {'name': 'capture', 'command': capture, 'marker': 'capture/summary.json'},
    ]
    judge = None
    if purpose == 'evaluation':
        from judge_config import judge_policy
        environment = pool_model_environment(env_file)
        policy = judge_policy(env_file=env_file, environ=environment)
        judge = {'model': policy['model'],
                 'base_url': environment.get('OSNATIVE_JUDGE_BASE_URL') or environment.get('OPENAI_BASE_URL'),
                 'timeout_s': policy['timeout_s'],
                 'api_format': environment.get('OSNATIVE_JUDGE_API_FORMAT') or 'chat_completions'}
        from osnativeworld.model_config import runtime_model_values
        judge_settings = runtime_model_values({
            'OPENAI_MODEL': judge['model'], 'OPENAI_BASE_URL': judge['base_url'],
            'OPENAI_API_FORMAT': judge['api_format'],
            'OPENAI_API_KEY': environment.get('OSNATIVE_JUDGE_API_KEY') or environment.get('OPENAI_API_KEY'),
        })
        if judge_settings['OSA_MODEL_API'] != 'openai-completions':
            raise ValueError('The evaluation judge requires a Chat Completions API')
        if not math.isfinite(judge['timeout_s']) or judge['timeout_s'] <= 0:
            raise ValueError('Judge timeout must be finite and positive')
        stages += [
            {'name': 'scores', 'command': [sys.executable, str(ROOT / 'scripts/score_worker_pool.py'),
                '--run', str(output / 'capture'), '--output', str(output / 'scores'),
                '--env-file', str(env_file)], 'marker': 'scores/summary.json'},
            {'name': 'statistics', 'command': [sys.executable, str(ROOT / 'scripts/summarize_results.py'),
                '--summary', str(output / 'scores/summary.json'), '--run', str(output / 'capture'),
                '--output', str(output / 'statistics')], 'marker': 'statistics/statistics.json'},
        ]
    else:
        stages += [
            {'name': 'material', 'command': [sys.executable, '-m', 'osnativeworld.training_collect',
                '--run', str(output / 'capture'), '--output', str(output / 'material')],
                'marker': 'material/collection.json'},
            {'name': 'dataset', 'command': [sys.executable, '-m', 'osnativeworld.sft_dataset',
                '--collection', str(output / 'material/collection.json'), '--reasoning', reasoning,
                '--output', str(output / 'dataset')], 'marker': 'dataset/manifest.json'},
        ]
    identity = {'purpose': purpose, 'models': models, 'judge': judge,
                'pool_config_sha256': sha(worker_config), 'experiment': config.public_dict(),
                'training_suite_sha256': suite_hash, 'scenes': list(scenes or []),
                'reasoning': reasoning if purpose == 'sft' else None}
    return {'output': str(output), 'env_file': str(env_file), 'identity': identity,
            'workers': len(prepared), 'scenarios': len(jobs),
            'tasks': sum(len(job['scenario']['tasks']) for job in jobs), 'stages': stages}


def verify_derived_outputs(output, saved):
    hashes = saved.get('output_sha256')
    if not hashes:
        raise ValueError('Completed stage has no output checksums')
    for reference, expected in hashes.items():
        path = output / reference
        if not path.is_file() or path.is_symlink() or sha(path) != expected:
            raise ValueError('Completed export changed or missing: ' + reference)


def execute(plan, *, resume=False, retry_failed=False, judge_retries=0, runner=None):
    """Never invoke a later stage after an incomplete capture or score."""
    runner = runner or subprocess.run
    output = Path(plan['output'])
    registration = output / 'experiment.json'
    if output.exists() and not resume:
        raise ValueError('Experiment exists; use --resume or choose a new directory')
    if resume:
        if not registration.is_file():
            raise ValueError('Resume requires experiment.json from this workflow')
        previous = json.loads(registration.read_text())
        # Older experiments also recorded this script's bytes. Resume depends
        # on the experiment inputs and settings, not an unchanged checkout.
        previous_identity = {key: value for key, value in previous['identity'].items()
                             if key != 'workflow_sha256'}
        if previous_identity != plan['identity']:
            raise ValueError('Experiment model, parameters, suite or configuration changed; start a new output directory')
    else:
        output.mkdir(parents=True, mode=0o700)
        save(registration, {'protocol': 'osnative.experiment.v1', **plan})
    environment = pool_model_environment(plan['env_file'])
    environment['PYTHONPATH'] = str(ROOT / 'src') + os.pathsep + str(ROOT / 'scripts') + (
        os.pathsep + environment['PYTHONPATH'] if environment.get('PYTHONPATH') else '')
    with (output / 'experiment.lock').open('a') as lock:
        os.chmod(output / 'experiment.lock', 0o600)
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise ValueError('Another process owns this experiment') from None
        status_path = output / 'status.json'
        status = json.loads(status_path.read_text()) if status_path.exists() else {'stages': {}}
        for stage in plan['stages']:
            prior = status['stages'].get(stage['name'], {})
            if stage['name'] not in {'devices', 'capture', 'scores'} and prior.get('status') == 'complete':
                verify_derived_outputs(output, prior)
        for stage in plan['stages']:
            name = stage['name']
            prior = status['stages'].get(name, {})
            # Capture and scores have their own authoritative resume checks.
            if name not in {'devices', 'capture', 'scores'} and prior.get('status') == 'complete':
                verify_derived_outputs(output, prior)
                continue
            command = list(stage['command'])
            directory = output / name
            if name in {'capture', 'scores'} and directory.exists():
                command.append('--resume')
            elif name != 'devices' and directory.exists():
                archive = output / 'incomplete-exports' / name / datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
                archive.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
                directory.rename(archive)
                status.setdefault('preserved_exports', []).append(str(archive.relative_to(output)))
            if name == 'capture' and retry_failed and directory.exists():
                command.append('--retry-failed')
            if name == 'scores' and judge_retries:
                command += ['--judge-retries', str(judge_retries), '--retry-judge-errors']
            status['stages'][name] = {'status': 'running'}
            status['status'] = 'running'
            save(status_path, status)
            print('Experiment stage: ' + name, flush=True)
            result = runner(command, cwd=ROOT, env=environment, check=False)
            if result.returncode:
                status['stages'][name] = {'status': 'incomplete', 'exit_code': result.returncode}
                status['status'] = 'incomplete'
                save(status_path, status)
                return result.returncode
            marker = output / stage['marker']
            if stage.get('receipt'):
                save(marker, {'status': 'prepared', 'workers': plan['workers'],
                              'pool_config_sha256': plan['identity']['pool_config_sha256']})
            if not marker.is_file():
                raise ValueError('Stage returned success without its required artifact: ' + stage['marker'])
            hashes = ({str(p.relative_to(output)): sha(p) for p in directory.rglob('*') if p.is_file()}
                      if name not in {'devices', 'capture', 'scores'} else {stage['marker']: sha(marker)})
            status['stages'][name] = {'status': 'complete', 'output_sha256': hashes}
            save(status_path, status)
        status['status'] = 'complete'
        if plan['identity']['purpose'] == 'sft':
            dataset = json.loads((output / 'dataset/manifest.json').read_text())
            if not dataset.get('splits', {}).get('train'):
                status['status'] = 'no_training_examples'
                status['rejection_reasons'] = dataset.get('rejection_reasons', {})
                save(status_path, status)
                print(json.dumps(status, ensure_ascii=False, indent=2))
                return 2
        save(status_path, status)
    print(json.dumps({'output': str(output), 'status': status['status']}, ensure_ascii=False))
    return 0


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--purpose', choices=['evaluation', 'sft'], default='evaluation')
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--workers', type=int, help=f'Number of isolated emulators, 1..{MAX_WORKERS} (default: 1)')
    parser.add_argument('--worker-config', type=Path, help='Custom worker JSON with independent AVDs and runtime ports')
    parser.add_argument('--training-suite', type=Path)
    parser.add_argument('--scene', action='append', help='Select complete scenarios or training templates')
    parser.add_argument('--reasoning', choices=['answer', 'think'], default='answer')
    parser.add_argument('--resume', action='store_true')
    parser.add_argument('--retry-failed', action='store_true')
    parser.add_argument('--judge-retries', type=int, default=0)
    parser.add_argument('--dry-run', action='store_true', help='Validate and print the plan; create no files and make no calls')
    args = parser.parse_args(argv)
    if args.retry_failed and not args.resume:
        parser.error('--retry-failed requires --resume')
    if not 0 <= args.judge_retries <= 10:
        parser.error('--judge-retries must be in 0..10')
    try:
        plan = build_plan(args.output, purpose=args.purpose, workers=args.workers,
                          worker_config=args.worker_config,
                          training_suite=args.training_suite, scenes=args.scene, reasoning=args.reasoning)
        if args.dry_run:
            print(json.dumps({**plan, 'model_calls': 0, 'devices_started': 0, 'output_created': False}, ensure_ascii=False, indent=2))
            return 0
        return execute(plan, resume=args.resume, retry_failed=args.retry_failed, judge_retries=args.judge_retries)
    except (OSError, ValueError, KeyError, TypeError) as error:
        parser.error(str(error))


if __name__ == '__main__':
    raise SystemExit(main())
