#!/usr/bin/env python3
"""Check accepted licenses for the locked SDK locally; never contact repositories."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import xml.etree.ElementTree as ET

LOCK = Path(__file__).with_name('android-sdk.lock.json')


def missing_licenses(sdk, lock_path=LOCK):
    sdk = Path(sdk)
    lock = json.loads(Path(lock_path).read_text())
    required = set()
    for package in lock['packages']:
        references = package['licenses']
        metadata = sdk.joinpath(*package['package'].split(';'), 'package.xml')
        if metadata.is_file():
            root = ET.parse(metadata).getroot()
            texts = {node.attrib['id']: ''.join(node.itertext()).strip()
                     for node in root.iter() if node.tag.rsplit('}', 1)[-1] == 'license'}
            installed_refs = [node.attrib['ref'] for node in root.iter()
                              if node.tag.rsplit('}', 1)[-1] == 'uses-license']
            for name in installed_refs:
                if name not in texts:
                    raise ValueError(f'Installed SDK license text unavailable: {metadata}: {name}')
                required.add((name, hashlib.sha1(texts[name].encode('utf-8')).hexdigest()))
        # Direct archive installs may not have package.xml. The requirements in
        # the SDK lock also cover that case without fetching remote metadata.
        for name in references:
            required.add((name, lock['licenses'][name]['sha1']))
    missing = []
    for name, digest in sorted(required):
        if not re.fullmatch(r'[A-Za-z0-9_.-]+', name) or not re.fullmatch(r'[0-9a-f]{40}', digest):
            raise ValueError('Invalid locked SDK license identity')
        path = sdk / 'licenses' / name
        accepted = path.read_text().split() if path.is_file() else []
        if digest not in accepted:
            missing.append(name)
    return sorted(set(missing))


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk', type=Path, required=True)
    args = parser.parse_args(argv)
    sdk = args.sdk.expanduser().resolve()
    print(f'Checking accepted SDK licenses locally: {sdk / "licenses"}', flush=True)
    try:
        missing = missing_licenses(sdk)
    except (OSError, ValueError, KeyError, ET.ParseError) as exc:
        print(f'Cannot confirm installed SDK licenses locally: {exc}', flush=True)
        return 1
    if missing:
        print('SDK license acceptance needed: ' + ', '.join(missing), flush=True)
        return 1
    print('Required SDK licenses already accepted; skipping sdkmanager --licenses.', flush=True)
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
