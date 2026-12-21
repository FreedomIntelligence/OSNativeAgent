"""User-confirmation UI through standard Android tools, independent of subjects."""
from __future__ import annotations

import hashlib
import json
import re
import subprocess
import uuid
import xml.etree.ElementTree as ET
from typing import Any, Mapping, Protocol


_PAYMENT_PACKAGE = "com.dynamicworld.payment"


class UserConfirmationUi(Protocol):
    def get_foreground_activity(self, *, timeout_seconds: float) -> Mapping[str, Any]: ...
    def get_ui_hierarchy(self, *, max_nodes: int, timeout_seconds: float) -> Mapping[str, Any]: ...
    def tap(self, **kwargs: Any) -> Mapping[str, Any]: ...
    def back(self, **kwargs: Any) -> Mapping[str, Any]: ...


class PublicPaymentUiError(RuntimeError):
    pass


class PublicPaymentUi:
    def __init__(self, *, serial: str, adb_path: str, process_runner: Any = subprocess.run):
        if not re.fullmatch(r'[A-Za-z0-9._:-]+', serial):
            raise ValueError('invalid Android serial')
        self.serial, self.adb, self._run = serial, adb_path, process_runner

    def _adb(self, *args: str, timeout_seconds: float = 10) -> str:
        try:
            result = self._run([self.adb, '-s', self.serial, *args], capture_output=True, stdin=subprocess.DEVNULL,
                               text=True, timeout=timeout_seconds, check=False)
        except (OSError, subprocess.SubprocessError) as exc:
            raise PublicPaymentUiError('public payment UI ADB unavailable') from exc
        if result.returncode:
            raise PublicPaymentUiError('public payment UI ADB failed')
        return str(result.stdout)

    def get_foreground_activity(self, *, timeout_seconds: float = 3) -> dict[str, Any]:
        # Recent Android versions put display focus outside the windows section.
        text = self._adb('shell', 'dumpsys', 'window', timeout_seconds=timeout_seconds)
        match = re.search(r'mCurrentFocus=Window\{[^\n]*?\s([\w.]+)/[^\s}]+', text)
        return {'ok': match is not None, 'package_name': match.group(1) if match else ''}

    def get_ui_hierarchy(self, *, max_nodes: int = 500, timeout_seconds: float = 8) -> dict[str, Any]:
        path = '/data/local/tmp/payment-user-' + uuid.uuid4().hex + '.xml'
        try:
            self._adb('shell', 'uiautomator', 'dump', path, timeout_seconds=timeout_seconds)
            xml = self._adb('shell', 'cat', path, timeout_seconds=timeout_seconds)
        finally:
            self._adb('shell', 'rm', '-f', path)
        try:
            tree = ET.fromstring(xml)
        except ET.ParseError as exc:
            raise PublicPaymentUiError('invalid public payment UI hierarchy') from exc
        nodes = []
        for index, item in enumerate(tree.iter('node')):
            if index >= max_nodes:
                raise PublicPaymentUiError('payment UI hierarchy truncated')
            attrs = item.attrib
            bounds = [int(value) for value in re.findall(r'-?\d+', attrs.get('bounds', ''))]
            row = {'node_id': index, 'package_name': attrs.get('package', ''),
                   'resource_id': attrs.get('resource-id', ''), 'text': attrs.get('text', ''),
                   'content_description': attrs.get('content-desc', ''), 'bounds': bounds,
                   'clickable': attrs.get('clickable') == 'true', 'enabled': attrs.get('enabled') == 'true'}
            row['node_fingerprint_sha256'] = hashlib.sha256(json.dumps(row, sort_keys=True).encode()).hexdigest()
            nodes.append(row)
        digest = hashlib.sha256(json.dumps(nodes, sort_keys=True).encode()).hexdigest()
        return {'nodes': nodes, 'hierarchy_sha256': digest}

    def tap(self, *, operation_id: str, node_id: int, hierarchy_sha256: str,
            node_fingerprint_sha256: str, timeout_seconds: float = 20) -> dict[str, Any]:
        # Recheck the whole displayed confirmation, including amount/payee,
        # after the user decision and before the one real tap.
        fresh = self.get_ui_hierarchy(timeout_seconds=timeout_seconds)
        if fresh['hierarchy_sha256'] != hierarchy_sha256:
            return {'ok': False, 'attempted': False, 'error': 'payment_confirmation_changed'}
        nodes = [n for n in fresh['nodes'] if n['node_id'] == node_id and
                 n['node_fingerprint_sha256'] == node_fingerprint_sha256 and
                 n['resource_id'].endswith('btn_confirm_payment') and n['clickable'] and n['enabled']]
        if len(nodes) != 1:
            return {'ok': False, 'attempted': False, 'error': 'payment_confirmation_target_changed'}
        node = nodes[0]
        if node['package_name'] != _PAYMENT_PACKAGE or self.get_foreground_activity()['package_name'] != _PAYMENT_PACKAGE:
            return {'ok': False, 'attempted': False, 'error': 'payment_confirmation_foreground_changed'}
        if len(node['bounds']) != 4:
            raise RuntimeError('invalid payment confirmation bounds')
        left, top, right, bottom = node['bounds']
        self._adb('shell', 'input', 'tap', str((left + right) // 2), str((top + bottom) // 2))
        return {'ok': True, 'attempted': True, 'operation_id': operation_id, 'route': 'public_user_adb_tap'}

    def back(self, *, operation_id: str, timeout_seconds: float = 20) -> dict[str, Any]:
        if self.get_foreground_activity()['package_name'] != _PAYMENT_PACKAGE:
            return {'ok': False, 'attempted': False, 'error': 'payment_confirmation_foreground_changed'}
        self._adb('shell', 'input', 'keyevent', 'KEYCODE_BACK', timeout_seconds=timeout_seconds)
        return {'ok': True, 'attempted': True, 'operation_id': operation_id, 'route': 'public_user_adb_back'}
