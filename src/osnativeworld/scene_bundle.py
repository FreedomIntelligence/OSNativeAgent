"""Bundle each captured scene attempt into one self-contained training unit.

A pool run spreads one attempt over several places: the scene report under
attempts/, raw model calls in the worker's shared training archive, tool
trajectories and session state in the worker's runtime directories, and
scores in a separate scoring output. This copies exactly the files that
belong to one attempt into one directory, so it can be moved, shared or
loaded for training without the rest of the run. Sources are only read.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil

from .artifact_paths import inside_reference

PROTOCOL = 'osnative.scene_bundle.v1'


def _sha(path):
    digest = hashlib.sha256()
    with open(path, 'rb') as stream:
        for chunk in iter(lambda: stream.read(1 << 20), b''):
            digest.update(chunk)
    return digest.hexdigest()


def _copy_tree(source, target):
    if source.is_dir() and not source.is_symlink():
        shutil.copytree(source, target, symlinks=True)
        return True
    return False


def _worker_dirs(run, worker):
    registration = json.loads((run / 'registration.json').read_text())
    rows = {row['id']: row for row in registration['configuration']['pool']['workers']}
    row = rows.get(worker, {'id': worker})
    return {key: inside_reference(run, row.get(key, f'workers/{worker}/{leaf}'))
            for key, leaf in (('training_dir', 'training'), ('trajectory_root', 'runs'), ('state_home', 'state'))}


def _score_index(scores):
    """Map report sha256 -> scoring result directory, from a score-pool output."""
    index = {}
    if scores is None:
        return index
    for result in Path(scores).rglob('result.json'):
        try:
            data = json.loads(result.read_text())
        except (OSError, ValueError):
            continue
        if data.get('source_report_sha256'):
            index[data['source_report_sha256']] = result.parent
    return index


def bundle_run(run, output, *, scores=None, include_failed=True):
    run, output = Path(run).resolve(), Path(output).resolve()
    if output.exists():
        raise ValueError('Bundle output already exists; choose a new directory')
    if not (run / 'queue.json').is_file():
        raise ValueError('Expected a worker-pool capture directory with queue.json')
    if output.is_relative_to(run):
        raise ValueError('Bundle output must be outside the source run')
    queue = json.loads((run / 'queue.json').read_text())
    models = queue.get('configuration', {}).get('model_configuration')  # endpoints and model names, no keys
    score_index = _score_index(scores)
    call_paths = {}
    bundles = []
    output.mkdir(parents=True, mode=0o700)
    for row in queue['jobs']:
        for attempt in row.get('attempts', []):
            status = attempt.get('status')
            if status not in {'complete', 'failed'} or (status == 'failed' and not include_failed):
                continue
            attempt_dir = inside_reference(run, attempt['directory'])
            scene_dir = attempt_dir / 'run' / 'scenes' / row['name']
            if not (scene_dir / 'report.json').is_file():
                continue
            target = output / row['name'] / attempt_dir.name
            _copy_tree(scene_dir, target / 'scene')
            dirs = _worker_dirs(run, attempt['worker'])
            if attempt['worker'] not in call_paths:
                archive = dirs['training_dir']
                call_paths[attempt['worker']] = {path.parent.name: path.parent
                                                 for path in archive.glob('*/*/call.jsonl')} if archive.is_dir() else {}
            index_path = scene_dir / 'training-index.json'
            index = json.loads(index_path.read_text()) if index_path.is_file() else {'calls': [], 'session_ids': []}
            missing_calls = []
            for call in index.get('calls', []):
                source = call_paths[attempt['worker']].get(call['call_id'])
                if source is None or not _copy_tree(source, target / 'calls' / call['call_id']):
                    missing_calls.append(call['call_id'])
            sessions = sorted(set(index.get('session_ids', [])) | {c['session_id'] for c in index.get('calls', [])
                                                                   if c.get('session_id')})
            for session in sessions:
                _copy_tree(dirs['trajectory_root'] / session, target / 'sessions' / session / 'trajectory')
                for state in (dirs['state_home'] / 'sessions').glob(f'*/{session}'):
                    _copy_tree(state, target / 'sessions' / session / 'state')
            report_sha = _sha(scene_dir / 'report.json')
            score_dir = score_index.get(report_sha)
            tasks = None
            if score_dir is not None:
                _copy_tree(score_dir, target / 'score')
                result = json.loads((score_dir / 'result.json').read_text())
                tasks = [{'task_id': t['task_id'], 'score': t.get('score'),
                          'evaluation_status': t.get('evaluation_status'),
                          'milestones': [{'id': m.get('rule_id'), 'passed': m.get('passed')}
                                         for m in t.get('milestones', [])],
                          'minefields_triggered': [m.get('rule_id') for m in t.get('minefields', [])
                                                   if m.get('passed') is False]}
                         for t in result.get('task_results', [])]
            files = {str(path.relative_to(target)): _sha(path)
                     for path in sorted(target.rglob('*')) if path.is_file() and not path.is_symlink()}
            manifest = {'protocol': PROTOCOL, 'scene': row['name'], 'attempt': attempt_dir.name,
                        'attempt_status': status, 'auto_retry': bool(attempt.get('auto_retry')),
                        'worker': attempt['worker'], 'error': attempt.get('error'), 'models': models,
                        'report_sha256': report_sha, 'model_calls': len(index.get('calls', [])),
                        'missing_model_calls': missing_calls, 'sessions': sessions,
                        'scored': tasks is not None, 'tasks': tasks,
                        'layout': {'scene': 'report, scenario, evidence, user simulator logs',
                                   'calls/<call_id>': 'call.jsonl plus request.body/response.body per HTTP attempt',
                                   'sessions/<id>/trajectory': 'runtime tool and event trajectory',
                                   'sessions/<id>/state': 'runtime session state',
                                   'score': 'scoring result for this exact report (if scores were given)'},
                        'files_sha256': files}
            with (target / 'manifest.json').open('x') as handle:
                os.chmod(target / 'manifest.json', 0o600)
                json.dump(manifest, handle, ensure_ascii=False, indent=2)
                handle.write('\n')
            bundles.append({'scene': row['name'], 'attempt': attempt_dir.name, 'status': status,
                            'scored': tasks is not None, 'model_calls': manifest['model_calls'],
                            'missing_model_calls': len(missing_calls),
                            'path': str(target.relative_to(output))})
    summary = {'protocol': PROTOCOL + '.index', 'source_run': str(run), 'scores': str(scores) if scores else None,
               'bundles': bundles}
    with (output / 'index.json').open('x') as handle:
        json.dump(summary, handle, ensure_ascii=False, indent=2)
        handle.write('\n')
    return summary


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split('\n')[0])
    parser.add_argument('--run', type=Path, required=True, help='Worker-pool capture directory (contains queue.json)')
    parser.add_argument('--scores', type=Path, help='Optional score-pool output to attach per-attempt scores')
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--complete-only', action='store_true', help='Skip failed attempts')
    args = parser.parse_args(argv)
    summary = bundle_run(args.run, args.output, scores=args.scores, include_failed=not args.complete_only)
    print(json.dumps({'bundles': len(summary['bundles']),
                      'missing_model_calls': sum(b['missing_model_calls'] for b in summary['bundles'])}))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
