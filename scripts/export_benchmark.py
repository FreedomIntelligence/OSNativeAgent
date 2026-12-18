#!/usr/bin/env python3
"""Export the current source checkout to a fresh directory without local state."""
import argparse
import json
from pathlib import Path
import shutil
import subprocess

ROOT = Path(__file__).resolve().parents[1]
FORBIDDEN = {
    '.git', '.agent', '.state', '.venv', 'venv', 'node_modules', '__pycache__',
    'build', '.gradle', '.cxx', '.externalNativeBuild', '.pytest_cache',
    '.mypy_cache', '.ruff_cache', 'results', 'artifacts', 'logs', 'dist',
    'captures', 'htmlcov',
}


def private_artifact(path):
    return (
        any(part in FORBIDDEN or part.startswith('.venv-') or part.endswith('.egg-info')
            for part in path.parts)
        or path.name in {'local.properties', '.DS_Store', 'Thumbs.db', '.coverage'}
        or (path.name.startswith('.env') and path.name != '.env.example')
        or path.suffix.lower() in {
            '.key', '.pem', '.jks', '.keystore', '.p12', '.pyc', '.pyo',
            '.log', '.pid', '.aab', '.apks',
        }
        or (path.suffix.lower() == '.apk' and path.parent != Path('apks'))
    )


def export(output, *, root=None):
    root = (ROOT if root is None else Path(root)).resolve()
    output = Path(output).resolve()
    if output.exists():
        raise ValueError('Output already exists; select a fresh directory')
    names = subprocess.check_output(
        ['git', 'ls-files', '-z', '--cached', '--others', '--exclude-standard'],
        cwd=root,
    ).decode().split('\0')
    files = []
    for name in sorted(set(names) - {''}):
        path = Path(name)
        source = root / path
        # The working tree is the exported content, including unstaged deletions.
        if not source.exists() and not source.is_symlink():
            continue
        if private_artifact(path):
            raise ValueError('Private or generated artifact in source checkout: ' + name)
        if source.is_symlink() or not source.is_file() or not source.resolve().is_relative_to(root):
            raise ValueError('Not a regular distributable file: ' + name)
        files.append(path)
    output.mkdir(parents=True)
    for path in files:
        target = output / path
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(root / path, target)
    return {'output': str(output), 'files': len(files)}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    print(json.dumps(export(args.output)))
