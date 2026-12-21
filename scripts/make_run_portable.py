#!/usr/bin/env python3
"""Copy a saved run and rebase legacy summary references without changing evidence."""
import argparse
import json
from pathlib import Path
import shutil
import sys
ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'src'))
from osnativeworld.artifact_paths import inside_reference


def portable_run(source, output, *, previous_root=None):
    source, output = Path(source).resolve(), Path(output).resolve()
    previous_root = Path(previous_root).absolute() if previous_root else source
    if output.exists() or output.is_relative_to(source) or source.is_relative_to(output):
        raise ValueError('Select a new independent output directory')
    summary = json.loads((source / 'summary.json').read_text())
    for scene in summary['scenes']:
        for key in ('report', 'score_summary', 'scene_dir'):
            if not scene.get(key):
                continue
            path = Path(scene[key])
            if path.is_absolute():
                try:
                    path = path.relative_to(previous_root)
                except ValueError:
                    raise ValueError('Absolute reference outside the declared previous run root; supply --previous-root') from None
            target = inside_reference(source, path.as_posix())
            if not target.exists() or target.is_symlink():
                raise ValueError('Missing or symbolic artifact reference: ' + key)
            scene[key] = path.as_posix()
    summary['path_base'] = 'run_directory'
    # Symlinks are preserved rather than followed; references to external data
    # are rejected above and by the source-bound exporter after copying.
    shutil.copytree(source, output, symlinks=True)
    (output / 'summary.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2) + '\n')
    (output / 'summary.json').chmod(0o600)
    return {'output': str(output), 'scene_count': len(summary['scenes']), 'evidence_modified': False}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--previous-root', type=Path, help='Original run directory for a copy that still contains old absolute paths')
    args = parser.parse_args(argv)
    print(json.dumps(portable_run(args.run, args.output, previous_root=args.previous_root)))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
