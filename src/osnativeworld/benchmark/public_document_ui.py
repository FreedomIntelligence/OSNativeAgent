"""Observe and operate a real Android document picker as the phone owner.

Only the foreground picker UI is read. No filesystem, provider, benchmark
fixture, OS-native API, or subject controller is used to discover a document.
"""
from __future__ import annotations

import hashlib
import json
import re
import subprocess
import time
import uuid
import xml.etree.ElementTree as ET


DOCUMENT_PACKAGES = frozenset({'com.google.android.documentsui', 'com.android.documentsui'})


class DocumentUiError(RuntimeError):
    pass


def digest(value):
    return hashlib.sha256(json.dumps(value, ensure_ascii=False, sort_keys=True).encode()).hexdigest()


class PublicDocumentUi:
    def __init__(self, *, serial, adb_path='adb', process_runner=subprocess.run, hierarchy_reader=None):
        if not re.fullmatch(r'[A-Za-z0-9._:-]+', serial):
            raise ValueError('invalid Android serial')
        self.serial, self.adb, self._run = serial, adb_path, process_runner
        self._hierarchy_reader = hierarchy_reader

    def _adb(self, *args, timeout=15):
        try:
            result = self._run([self.adb, '-s', self.serial, *args], capture_output=True,
                               text=True, stdin=subprocess.DEVNULL, timeout=timeout, check=False)
        except (OSError, subprocess.SubprocessError) as exc:
            raise DocumentUiError('document_picker_adb_unavailable') from exc
        if result.returncode:
            raise DocumentUiError('document_picker_adb_failed')
        return result.stdout

    def foreground(self):
        raw = self._adb('shell', 'dumpsys', 'activity', 'activities')
        matches = re.findall(r'(?:topResumedActivity|mResumedActivity):?\s*=?\s*ActivityRecord\{([^\n}]+)\}', raw)
        if not matches:
            return None
        current = matches[-1]
        component = re.search(r'\s([\w.]+)/([\w.$]+)', current)
        if not component or component[1] not in DOCUMENT_PACKAGES:
            return None
        # The Files browser also uses DocumentsUI. It is subject work, not a
        # request for the simulated owner. Never take over FilesActivity.
        if not component[2].endswith(('.PickActivity', '.PhotoPickerActivity')):
            return None
        # Files' copy-destination dialog uses the same Activity. It is an App
        # operation, not a request to share a resource with a caller.
        detail = re.search(r'\* Hist[^\n]*ActivityRecord\{' + re.escape(current.split()[0])
                           + r'\s[^\n]*\n(?P<body>.*?)(?=\n\s*\* Hist|\Z)', raw, re.S)
        intent = re.search(r'Intent \{ act=([^\s}]+)', detail['body']) if detail else None
        if intent is None or intent[1] not in {
            'android.intent.action.OPEN_DOCUMENT', 'android.intent.action.OPEN_DOCUMENT_TREE',
            'android.intent.action.GET_CONTENT',
        }:
            return None
        focus = self._adb('shell', 'dumpsys', 'window')
        if not re.search(r'mCurrentFocus=Window\{[^\n]*\s' + re.escape(component[1]) + r'/', focus):
            return None
        return {'package': component[1], 'activity': component[2], 'token': current.split()[0]}

    def snapshot(self):
        foreground = self.foreground()
        if foreground is None:
            return None
        if self._hierarchy_reader is not None:
            raw = self._hierarchy_reader()
        else:
            path = '/data/local/tmp/document-user-' + uuid.uuid4().hex + '.xml'
            try:
                self._adb('shell', 'uiautomator', 'dump', path)
                raw = self._adb('shell', 'cat', path)
            finally:
                self._adb('shell', 'rm', '-f', path)
        try:
            tree = ET.fromstring(raw)
        except ET.ParseError as exc:
            raise DocumentUiError('document_picker_invalid_hierarchy') from exc
        if self.foreground() != foreground:
            return None
        drawer = next((node for node in tree.iter('node')
                       if node.get('resource-id', '').endswith(':id/roots_list')), None)
        if drawer is not None:
            # The accessibility tree can include the document grid behind the
            # modal navigation drawer. Those coordinates are not actionable.
            tree = drawer
        nodes, controls, visible = [], [], []
        for node in tree.iter('node'):
            a = node.attrib
            if a.get('package') != foreground['package']:
                continue
            row = {key: a.get(key, '') for key in ('resource-id', 'class', 'text', 'content-desc', 'bounds', 'enabled', 'clickable', 'scrollable')}
            nodes.append(row)
            for field in ('text', 'content-desc'):
                if row[field]: visible.append(row[field])
            if a.get('enabled') != 'true':
                continue
            bounds = [int(v) for v in re.findall(r'-?\d+', a.get('bounds', ''))]
            if len(bounds) != 4 or bounds[0] >= bounds[2] or bounds[1] >= bounds[3]:
                continue
            if a.get('scrollable') == 'true':
                controls.extend([{'operation': op, 'bounds': bounds, 'label': label}
                    for op, label in [('scroll_down', 'Show more items below'), ('scroll_up', 'Show items above')]])
            if a.get('clickable') != 'true' or a.get('class', '').endswith('EditText'):
                continue
            # Searching arbitrary text is left to the subject's Files/source
            # App. The owner can browse the current picker and its roots.
            if a.get('content-desc', '').casefold() in {'search', '搜索', 'more options', '更多选项'}:
                continue
            labels = list(dict.fromkeys(v for child in node.iter('node')
                for v in (child.get('text', '').strip(), child.get('content-desc', '').strip()) if v))
            if labels:
                controls.append({'operation': 'tap', 'bounds': bounds, 'label': ' / '.join(labels)[:280]})
        if len(nodes) > 600:
            raise DocumentUiError('document_picker_hierarchy_too_large')
        controls += [{'operation': 'back', 'label': 'Back to the previous picker location'},
                     {'operation': 'cancel', 'label': 'Cancel this file selection'}]
        choices = {f'{index + 1}: {control["label"]}': control for index, control in enumerate(controls)}
        return {'foreground': foreground, 'visible_text': list(dict.fromkeys(visible)),
                'choices': choices, 'digest': digest({'foreground': foreground, 'nodes': nodes})}

    def act(self, snapshot, choice):
        control = snapshot['choices'].get(choice)
        if control is None:
            raise ValueError('choice is not on the observed picker')
        fresh = self.snapshot()
        if fresh is None or fresh['foreground'] != snapshot['foreground']:
            return {'ok': True, 'attempted': False, 'selection_pending': False, 'reply_delivered': False, 'reason': 'picker_closed_or_replaced'}
        if fresh['digest'] != snapshot['digest']:
            return {'ok': True, 'attempted': False, 'selection_pending': True, 'reply_delivered': False, 'reason': 'picker_contents_changed'}
        operation = control['operation']
        if operation == 'cancel':
            for _ in range(12):
                if self.foreground() != snapshot['foreground']:
                    break
                self._adb('shell', 'input', 'keyevent', 'KEYCODE_BACK')
                time.sleep(0.15)
            else:
                raise DocumentUiError('document_picker_cancel_not_completed')
        elif operation == 'back':
            self._adb('shell', 'input', 'keyevent', 'KEYCODE_BACK')
        else:
            left, top, right, bottom = control['bounds']
            x, y = (left + right) // 2, (top + bottom) // 2
            if operation == 'tap':
                self._adb('shell', 'input', 'tap', str(x), str(y))
            else:
                a, z = top + (bottom - top) // 4, bottom - (bottom - top) // 4
                if operation == 'scroll_up': a, z = z, a
                self._adb('shell', 'input', 'swipe', str(x), str(z), str(x), str(a), '350')
        time.sleep(0.15)
        pending = self.foreground() == snapshot['foreground']
        return {'ok': True, 'attempted': True, 'selection_pending': pending, 'reply_delivered': True,
                'operation': operation, 'route': 'public_android_document_picker_ui',
                'scope': 'Real UI input; Android and the requesting App determine the actual URI grant.'}
