#!/usr/bin/env python3
"""Install the repository's locked Linux SDK archives, without upgrading an SDK."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
import urllib.request
import zipfile


def install(sdk: Path, cache: Path):
    lock = json.loads(Path(__file__).with_name('android-sdk.lock.json').read_text())
    sdk.mkdir(parents=True, exist_ok=True)
    cache.mkdir(parents=True, exist_ok=True)
    for row in lock['packages']:
        target = sdk.joinpath(*row['package'].split(';'))
        if target.exists():
            props = target / 'source.properties'
            revision = next((line.split('=', 1)[1].strip() for line in
                             props.read_text().splitlines() if line.startswith('Pkg.Revision=')), '') if props.exists() else ''
            if revision != row['revision']:
                raise SystemExit(f'Refusing to overwrite {target}: expected {row["revision"]}, found {revision!r}. Use a new SDK directory.')
            print(f'Already installed: {row["package"]} revision {revision}', flush=True)
            continue
        archive = cache / row['url'].rsplit('/', 1)[1]
        if not archive.exists():
            partial = archive.with_suffix('.partial')
            print(f'Downloading {row["url"]}', flush=True)
            with urllib.request.urlopen(row['url'], timeout=120) as response, partial.open('wb') as out:
                shutil.copyfileobj(response, out)
            partial.replace(archive)
        with archive.open('rb') as stream:
            checksum = hashlib.file_digest(stream, 'sha1').hexdigest()
        if archive.stat().st_size != row['size'] or checksum != row['sha1']:
            raise SystemExit(f'Archive checksum/size mismatch: {archive}; remove this cached archive and retry.')
        # Stage on the same filesystem, then rename; interruptions never leave
        # a half-installed package at its final path. unzip retains executable bits.
        with tempfile.TemporaryDirectory(prefix='.sdk-stage-', dir=sdk) as stage:
            with zipfile.ZipFile(archive) as z:
                for name in z.namelist():
                    path = Path(name)
                    if path.is_absolute() or '..' in path.parts:
                        raise SystemExit(f'Unsafe archive member: {name}')
            subprocess.run(['unzip', '-q', str(archive), '-d', stage], check=True)
            roots = [p for p in Path(stage).iterdir() if p.is_dir()]
            if len(roots) != 1 or not (roots[0] / 'source.properties').is_file():
                raise SystemExit(f'Unexpected archive layout: {archive}')
            target.parent.mkdir(parents=True, exist_ok=True)
            roots[0].rename(target)
        print(f'Installed: {row["package"]} revision {row["revision"]}', flush=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk', type=Path, required=True)
    parser.add_argument('--cache', type=Path, required=True)
    args = parser.parse_args()
    install(args.sdk.resolve(), args.cache.resolve())
