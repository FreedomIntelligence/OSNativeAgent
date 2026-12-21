"""Durable scene queue; execution, devices, scoring and task content are adapters."""
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import fcntl
import hashlib
import json
import os
from pathlib import Path
import queue
import threading
from .artifact_paths import inside_reference, relative_reference


class SceneExecutionError(RuntimeError):
    """Executor decision about worker reuse; the queue knows no device semantics."""
    def __init__(self, message, *, quarantine_worker=True, retry_scene=False):
        super().__init__(message)
        if not isinstance(quarantine_worker, bool) or not isinstance(retry_scene, bool):
            raise ValueError('quarantine_worker and retry_scene must be booleans')
        if retry_scene and quarantine_worker:
            raise ValueError('A scene is retried only on a reusable worker')
        self.quarantine_worker = quarantine_worker
        # Infrastructure failure (e.g. model service unavailable) on a healthy
        # device: the scene may run again from RESET in a new attempt.
        self.retry_scene = retry_scene


def digest(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, ensure_ascii=False, separators=(',', ':')).encode()).hexdigest()


def save(path, value):
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    temporary = path.with_name('.' + path.name + '.tmp')
    with temporary.open('w') as stream:
        temporary.chmod(0o600)
        json.dump(value, stream, ensure_ascii=False, indent=2)
        stream.write('\n')
        stream.flush()
        os.fsync(stream.fileno())
    temporary.replace(path)


def verify_completed(output, row):
    hashes = row.get('artifact_sha256', {})
    if not hashes:
        raise ValueError('Completed queue entry has no artifact hashes')
    for reference, expected in hashes.items():
        path = inside_reference(output, reference)
        if not path.is_file() or path.is_symlink() or hashlib.sha256(path.read_bytes()).hexdigest() != expected:
            raise ValueError('Completed artifact changed or missing: ' + reference)


def _resume_inputs(identity, jobs):
    """Compare actual work and settings, excluding retired source registrations."""
    return {'configuration': {key: value for key, value in identity.items() if key != 'sources'},
            'jobs': [{key: value for key, value in job.items()
                      if key not in {'source', 'user_fixture'}} for job in jobs]}


def run_pool(jobs, output, *, identity, workers, environment=None, resume=False, retry_failed=False, execute=None, prepare=None,
             resume_adapter=None, auto_retries=0, priority=None, before_work=None):
    """Only the supervisor changes queue.json; attempts never overwrite evidence."""
    if execute is None or not workers:
        raise ValueError('An executor and at least one worker are required')
    output = Path(output).resolve()
    if output.exists() and not resume:
        raise ValueError('Output exists; use --resume or select a new directory')
    if resume and not (output / 'queue.json').is_file():
        raise ValueError('Resume requires an existing queue.json')
    output.mkdir(parents=True, exist_ok=True, mode=0o700)
    with (output / 'pool.lock').open('a') as lock:
        os.chmod(output / 'pool.lock', 0o600)
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise ValueError('Another supervisor owns this output directory') from None
        return _schedule(jobs, output, identity, workers, environment or {}, resume, retry_failed, execute, prepare, resume_adapter,
                         auto_retries, priority, before_work)


def _schedule(jobs, output, identity, workers, environment, resume, retry_failed, execute, prepare, resume_adapter,
              auto_retries=0, priority=None, before_work=None):
    names = [job['name'] for job in jobs]
    if len(names) != len(set(names)) or any(Path(name).name != name or name in {'.', '..', ''} for name in names):
        raise ValueError('Scenario names must be unique basenames')
    inputs = _resume_inputs(identity, jobs)
    fingerprint = digest(inputs)
    if resume:
        state = json.loads((output / 'queue.json').read_text())
        if state.get('fingerprint') != fingerprint:
            # Authenticate the saved inputs before any adapter compares legacy
            # metadata. Execution still uses jobs; registration stays unchanged.
            registration = json.loads((output / 'registration.json').read_text())
            old_identity, old_jobs = registration['configuration'], registration['jobs']
            old_fingerprint = digest({'configuration': old_identity,
                'jobs': [{key: value for key, value in job.items()
                          if key not in {'source', 'user_fixture'}} for job in old_jobs]})
            previous_inputs = _resume_inputs(old_identity, old_jobs)
            if (state.get('fingerprint') not in {old_fingerprint, digest(previous_inputs)}
                    or previous_inputs['configuration'] != inputs['configuration']):
                raise ValueError('Resume configuration or scenario sources changed; use a new output directory')
            if previous_inputs != inputs and resume_adapter is not None:
                inputs = _resume_inputs(identity, resume_adapter(old_jobs, jobs))
            if previous_inputs != inputs:
                raise ValueError('Resume configuration or scenario sources changed; use a new output directory')
        if [row['name'] for row in state['jobs']] != names:
            raise ValueError('Resume queue has different scenario membership')
        for row in state['jobs']:
            if row['status'] == 'complete':
                verify_completed(output, row)
            elif row['status'] in {'running', 'interrupted'} or (retry_failed and row['status'] == 'failed'):
                row['status'] = 'pending'
    else:
        state = {'protocol': 'osnative.worker_queue.v1', 'fingerprint': fingerprint,
                 'configuration': identity, 'jobs': [{'name': name, 'status': 'pending', 'attempts': []} for name in names]}
        save(output / 'registration.json', {'protocol': 'osnative.pool_registration.v1', 'jobs': jobs, 'configuration': identity})
    pending = queue.Queue()
    by_name = {job['name']: job for job in jobs}
    # Queue order only changes dispatch: longest expected scenes first keeps
    # one long scene from starting last. queue.json keeps registration order.
    waiting = [row for row in state['jobs'] if row['status'] == 'pending']
    if priority:
        waiting.sort(key=lambda row: -priority.get(row['name'], 0))
    for row in waiting:
        pending.put(row)
    mutex = threading.Lock()
    stop = threading.Event()

    def publish():
        save(output / 'queue.json', state)
        rows = [row['outcome'] for row in state['jobs'] if row.get('outcome')]
        save(output / 'summary.json', {'mode': 'pool', 'path_base': 'run_directory',
             'dataset_role': identity.get('dataset_role', 'evaluation'), 'planned_scenes': len(jobs), 'scenes': rows,
             'queue_complete': all(row['status'] == 'complete' for row in state['jobs'])})

    publish()
    if prepare and not pending.empty():
        prepare()

    def work(worker):
        # Admission may wait for a phone owned by another workflow. Do not
        # reserve a scenario until that phone is available and verified.
        if stop.is_set() or pending.empty():
            return
        if before_work is not None:
            ready = before_work(worker, stop)
            if type(ready) is not bool:
                raise ValueError('Worker admission must return a boolean')
            if not ready:
                return
        while not stop.is_set():
            try:
                row = pending.get_nowait()
            except queue.Empty:
                return
            with mutex:
                number = len(row['attempts']) + 1
                attempt = output / 'attempts' / row['name'] / f'{number:04d}'
                # A crash before the old supervisor saved its intent can leave
                # an orphan directory. Preserve it and allocate another number.
                while attempt.exists():
                    number += 1
                    attempt = attempt.with_name(f'{number:04d}')
                row['status'] = 'running'
                row['worker'] = worker['id']
                row.pop('outcome', None)
                row['attempts'].append({'directory': relative_reference(attempt, output),
                                       'worker': worker['id'], 'started_at': datetime.now(timezone.utc).isoformat()})
                publish()
            print(f'[{worker["id"]}] {row["name"]}: attempt {number}', flush=True)
            try:
                attempt.mkdir(parents=True, exist_ok=False, mode=0o700)
                run_root = execute(by_name[row['name']], attempt, worker, environment, stop)
                run_root = Path(run_root).resolve()
                if not run_root.is_relative_to(attempt.resolve()):
                    raise ValueError('Executor artifacts must be inside its attempt directory')
                summary = json.loads((run_root / 'summary.json').read_text())
                if len(summary['scenes']) != 1 or summary['scenes'][0]['name'] != row['name']:
                    raise ValueError('Worker returned another scene')
                result = dict(summary['scenes'][0])
                if result.get('execution_valid') is not True:
                    raise ValueError('Worker execution was invalid')
                result['report'] = relative_reference(inside_reference(run_root, result['report']), output)
                if result.get('score_summary'):
                    result['score_summary'] = relative_reference(inside_reference(run_root, result['score_summary']), output)
                result['scene_dir'] = relative_reference(run_root / 'scenes' / row['name'], output)
                result['worker'] = worker['id']
                result['dataset_role'] = by_name[row['name']].get('dataset_role', 'evaluation')
                result['split_group'] = by_name[row['name']].get('split_group', row['name'])
                artifacts = {relative_reference(path, output): hashlib.sha256(path.read_bytes()).hexdigest()
                             for path in run_root.rglob('*') if path.is_file() and not path.is_symlink()}
                with mutex:
                    row.update(status='complete', outcome=result, artifact_sha256=artifacts)
                    row['attempts'][-1]['status'] = 'complete'
                    publish()
                print(f'[{worker["id"]}] {row["name"]}: complete', flush=True)
            except Exception as error:
                with mutex:
                    row['status'] = 'interrupted' if stop.is_set() else 'failed'
                    quarantine = getattr(error, 'quarantine_worker', True) is not False
                    row['attempts'][-1].update(status=row['status'], error=f'{type(error).__name__}: {error}',
                                                worker_quarantined=quarantine)
                    retried = sum(bool(a.get('auto_retry')) for a in row['attempts'])
                    retry = (not quarantine and not stop.is_set() and getattr(error, 'retry_scene', False)
                             and retried < auto_retries)
                    if retry:
                        row['status'] = 'pending'
                        row['attempts'][-1]['auto_retry'] = True
                    publish()
                print(f'[{worker["id"]}] {row["name"]}: {row["status"]}; '
                      + ('worker quarantined' if quarantine else 'worker continues')
                      + (f'; automatic retry {retried + 1}/{auto_retries}' if retry else ''), flush=True)
                if retry:
                    pending.put(row)
                if quarantine or stop.is_set():
                    return  # Unknown/device failures never receive another RESET here.
            finally:
                pending.task_done()

    executor = ThreadPoolExecutor(max_workers=len(workers))
    futures = [executor.submit(work, worker) for worker in workers]
    try:
        for future in futures:
            future.result()
    finally:
        stop.set()
        executor.shutdown(wait=True, cancel_futures=True)
        publish()
    return state

