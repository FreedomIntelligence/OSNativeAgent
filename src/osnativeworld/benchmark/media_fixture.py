"""Publish benchmark files through real Android storage and MediaStore."""

import hashlib
import json
import re
import shlex
import shutil
import subprocess
from pathlib import Path


ASSET_ROOT = Path(__file__).resolve().parents[3] / 'benchmark/assets'
SOURCE_ROOTS = {'Download/ChoirSources/', 'Pictures/MovePacking/', 'Pictures/PickupEvidence/'}
OUTPUT_ROOT = 'Download/OS/'


class MediaFixture:
    def __init__(self, serial, adb, spec):
        if set(spec) != {'manifest', 'manifest_sha256', 'initial_files'}:
            raise ValueError('media fixture requires manifest, manifest_sha256 and initial_files')
        path = (ASSET_ROOT / spec['manifest']).resolve()
        if not path.is_relative_to(ASSET_ROOT.resolve()):
            raise ValueError('media manifest must be a registered local asset')
        if hashlib.sha256(path.read_bytes()).hexdigest() != spec['manifest_sha256']:
            raise ValueError('media manifest hash changed')
        manifest = json.loads(path.read_text())
        self.serial, self.adb = serial, adb or shutil.which('adb') or 'adb'
        self.directory = path.parent
        self.items = {item['file']: item for item in manifest['files'] + manifest['photos']}
        for name, item in self.items.items():
            source = (self.directory / name).resolve()
            if source.parent != self.directory or Path(name).name != name:
                raise ValueError('media source must be a direct child of its asset directory')
            if str(Path(item['device_path']).parent) + '/' not in SOURCE_ROOTS:
                raise ValueError('media destination is outside managed fixture directories')
            if hashlib.sha256(source.read_bytes()).hexdigest() != item['sha256']:
                raise ValueError(f'media source hash changed: {name}')
        self.initial_files = list(spec['initial_files'])
        if len(set(self.initial_files)) != len(self.initial_files) or set(self.initial_files) - self.items.keys():
            raise ValueError('media initial_files contains unknown or duplicate assets')

    def _adb(self, *args):
        return subprocess.check_output([self.adb, '-s', self.serial, *args], text=True, timeout=30)

    def _shell(self, *args):
        return self._adb('shell', shlex.join(args))

    def _content(self, *args):
        return self._shell('su', '2000', 'content', *args)

    def _rows(self):
        paths = sorted(SOURCE_ROOTS | {OUTPUT_ROOT})
        where = ' OR '.join("relative_path='" + path + "'" for path in paths)
        # GUI and native file operations may choose different destinations.
        # Include public PDF copies outside the native tool's default folder.
        where += " OR mime_type='application/pdf'"
        raw = self._content('query', '--uri', 'content://media/external/file',
                            '--projection', '_id:_display_name:relative_path:_size:datetaken',
                            '--where', where)
        if not raw.strip() or raw.strip() == 'No result found.':
            return []
        result = []
        for line in raw.splitlines():
            match = re.fullmatch(r'Row: \d+ (.*)', line)
            if not match:
                raise ValueError('MediaStore did not return canonical rows: ' + line[:200])
            row = dict(field.split('=', 1) for field in match[1].split(', '))
            relative = row['relative_path'] + row['_display_name']
            result.append({'file': row['_display_name'], 'device_path': relative,
                           'media_id': int(row['_id']), 'size': int(row['_size']),
                           'taken_at': None if row['datetaken'] == 'NULL' else int(row['datetaken'])})
        return result

    def reset(self):
        pdf_hashes = {item['sha256'] for name, item in self.items.items() if name.lower().endswith('.pdf')}
        for row in self._rows():
            managed = str(Path(row['device_path']).parent) + '/' in SOURCE_ROOTS | {OUTPUT_ROOT}
            if not managed and row['file'].lower().endswith('.pdf'):
                digest = self._shell('sha256sum', '/storage/emulated/0/' + row['device_path']).split()[0]
                managed = digest in pdf_hashes
            if managed:
                self._content('delete', '--uri', 'content://media/external/file/' + str(row['media_id']))
        # These directories are reserved for this benchmark. Remove stale assets
        # from older versions too, so renamed future photos cannot leak at reset.
        for relative in sorted(SOURCE_ROOTS | {OUTPUT_ROOT}):
            directory = '/storage/emulated/0/' + relative
            self._shell('mkdir', '-p', directory)
            self._shell('find', directory, '-maxdepth', '1', '-type', 'f', '-delete')
        self.publish(self.initial_files)
        actual = {row['file'] for row in self.readback()['files'] if str(Path(row['device_path']).parent) + '/' in SOURCE_ROOTS}
        if actual != set(self.initial_files):
            raise ValueError('media initial state differs from the staged asset list')

    def publish(self, names):
        if not isinstance(names, (list, tuple)) or not names or set(names) - self.items.keys():
            if names == []:
                return
            raise ValueError('media.publish requires registered file names')
        for name in names:
            item = self.items[name]
            target = '/storage/emulated/0/' + item['device_path']
            self._shell('mkdir', '-p', str(Path(target).parent))
            self._adb('push', '-a', str(self.directory / name), target)
            self._content('call', '--uri', 'content://media', '--method', 'scan_file', '--arg', target)
            digest = self._shell('sha256sum', target).split()[0]
            if digest != item['sha256']:
                raise ValueError('published media hash differs: ' + name)
        rows = {row['file']: row for row in self._rows()}
        for name in names:
            if name not in rows or rows[name]['size'] <= 0:
                raise ValueError('published media is absent from MediaStore: ' + name)
            expected_time = self.items[name].get('taken_at')
            if expected_time is not None and rows[name]['taken_at'] != expected_time:
                raise ValueError('photo capture time differs: ' + name)

    def readback(self):
        rows = self._rows()
        for row in rows:
            path = '/storage/emulated/0/' + row['device_path']
            row['sha256'] = self._shell('sha256sum', path).split()[0]
        return {'files': rows, 'complete': True, 'pdf_copies_complete': True}
