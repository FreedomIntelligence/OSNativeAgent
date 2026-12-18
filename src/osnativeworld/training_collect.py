"""Collect pool/explicit runtime archives into portable, annotated source material."""
import argparse
import json
import os
from pathlib import Path
from .artifact_paths import inside_reference
from .training_export import export_training
from .sft_export import export_sft


def collect_training(run, output, *, archives=None):
    run, output = Path(run).resolve(), Path(output).resolve()
    if output.exists():
        raise ValueError('Collection output already exists; choose a new directory')
    if not (run / 'summary.json').is_file():
        raise ValueError('Saved run summary is required')
    roots = []
    if archives:
        roots = [(f'archive-{number}', Path(path).resolve()) for number, path in enumerate(archives)]
    else:
        registration = json.loads((run / 'registration.json').read_text())
        if registration.get('protocol') != 'osnative.pool_registration.v1':
            raise ValueError('Single-worker runs need --archive pointing at their private runtime training archive')
        for worker in registration['configuration']['pool']['workers']:
            roots.append((worker['id'], inside_reference(run, worker.get('training_dir', f'workers/{worker["id"]}/training'))))
    if any(not root.is_dir() or root.is_symlink() for _, root in roots):
        raise ValueError('A worker archive is missing; copy worker training directories with the saved run')
    if any(output.is_relative_to(root) for _, root in roots):
        raise ValueError('Collection output must be outside all source archives')
    output.mkdir(parents=True, mode=0o700)
    entries = []
    for name, archive in roots:
        if not any(archive.rglob('call.jsonl')):
            entries.append({'worker': name, 'status': 'no_captured_calls'})
            continue
        export_training(archive, output / name / 'raw')
        result = export_sft(output / name / 'raw/raw_steps.jsonl', output / name / 'pipeline', run=run)
        entries.append({'worker': name, 'status': 'complete', 'records': f'{name}/pipeline/records.jsonl',
                        'retained': result['retained'], 'records_sha256': result['output_sha256']['records.jsonl']})
    manifest = {'protocol': 'osnative.training_collection.v1', 'path_base': 'collection_directory', 'archives': entries}
    with (output / 'collection.json').open('x') as handle:
        os.chmod(output / 'collection.json', 0o600)
        json.dump(manifest, handle, ensure_ascii=False, indent=2)
        handle.write('\n')
    return manifest


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--archive', type=Path, action='append', help='Explicit archive for a standalone run; repeat if needed')
    args = parser.parse_args(argv)
    print(json.dumps(collect_training(args.run, args.output, archives=args.archive), ensure_ascii=False))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
