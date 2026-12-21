"""Source exports reflect current files and exclude local runtime state."""
from pathlib import Path
import subprocess

import pytest

from export_benchmark import export


def repository(path):
    path.mkdir()
    subprocess.run(['git', 'init', '-q', str(path)], check=True)
    return path


def write(root, name, text):
    file = root / name
    file.parent.mkdir(parents=True, exist_ok=True)
    file.write_text(text)
    return file


def track(root, name):
    subprocess.run(['git', 'add', '--', name], cwd=root, check=True)


def test_export_uses_working_tree_with_deleted_and_added_sources(tmp_path):
    root = repository(tmp_path / 'source')
    deleted = write(root, 'docs/removed.md', 'removed documentation')
    track(root, 'docs/removed.md')
    deleted.unlink()
    modified = write(root, 'README.md', 'previous text')
    track(root, 'README.md')
    modified.write_text('published text')
    write(root, 'src/osnativeworld/benchmark/cli.py', 'new command')
    write(root, 'scripts/export_training.py', 'new exporter')
    write(root, '.gitignore', '.env\nresults/\nruntime/.state/\n')
    write(root, '.env', 'local key')
    write(root, 'results/private.json', 'run output')
    write(root, 'runtime/.state/training/request.body', 'raw model request')

    output = tmp_path / 'export'
    result = export(output, root=root)

    assert not (output / 'docs/removed.md').exists()
    assert (output / 'README.md').read_text() == 'published text'
    assert (output / 'src/osnativeworld/benchmark/cli.py').read_text() == 'new command'
    assert (output / 'scripts/export_training.py').read_text() == 'new exporter'
    assert not (output / '.env').exists()
    assert not (output / 'results').exists()
    assert not (output / 'runtime/.state').exists()
    assert result['files'] == 4


@pytest.mark.parametrize('name', [
    '.env', 'config/signing.pem', 'apps/app/local.properties',
    'runtime/.state/training/request.body', 'results/report.json',
    'apps/app/build/app-debug.apk', 'unbundled.apk', 'src/__pycache__/module.pyc',
])
def test_export_rejects_private_and_generated_files_even_when_tracked(tmp_path, name):
    root = repository(tmp_path / 'source')
    write(root, name, 'private or generated content')
    track(root, name)
    output = tmp_path / 'export'

    with pytest.raises(ValueError, match='Private or generated artifact'):
        export(output, root=root)
    assert not output.exists()


def test_export_retains_example_configuration_and_bundled_apks(tmp_path):
    root = repository(tmp_path / 'source')
    write(root, '.env.example', 'MODEL=example')
    write(root, 'apks/example.apk', 'bundled artifact')
    output = tmp_path / 'export'
    assert export(output, root=root)['files'] == 2
    assert (output / '.env.example').is_file()
    assert (output / 'apks/example.apk').is_file()


@pytest.mark.parametrize('broken', [False, True])
def test_export_rejects_symlinks_including_broken_targets(tmp_path, broken):
    root = repository(tmp_path / 'source')
    target = tmp_path / 'outside.txt'
    if not broken:
        target.write_text('outside file')
    (root / 'linked.txt').symlink_to(target)
    with pytest.raises(ValueError, match='Not a regular distributable file'):
        export(tmp_path / 'export', root=root)


def test_export_never_overwrites_an_existing_destination(tmp_path):
    root = repository(tmp_path / 'source')
    output = tmp_path / 'export'
    output.mkdir()
    existing = write(output, 'README.md', 'existing content')
    with pytest.raises(ValueError, match='Output already exists'):
        export(output, root=root)
    assert existing.read_text() == 'existing content'
