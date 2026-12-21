"""Provision or inspect the authorized research phone, without starting model work."""

import argparse
import json
import re
import subprocess
import time
from pathlib import Path


PACKAGE = 'org.osnative.agent'
LISTENER = PACKAGE + '/' + PACKAGE + '.notifications.AgentNotificationListener'
ACCESSIBILITY = PACKAGE + '/' + PACKAGE + '.gui.AgentAccessibilityService'
PERMISSIONS = (
    'ACCESS_LOCAL_NETWORK', 'POST_NOTIFICATIONS', 'ACCESS_COARSE_LOCATION',
    'ACCESS_FINE_LOCATION', 'ACCESS_BACKGROUND_LOCATION', 'READ_CONTACTS',
    'READ_CALENDAR', 'WRITE_CALENDAR', 'READ_SMS', 'SEND_SMS', 'CALL_PHONE', 'READ_MEDIA_IMAGES',
)


def adb(serial, *arguments):
    return subprocess.check_output(['adb', '-s', serial, *arguments], text=True, stderr=subprocess.STDOUT).strip()


def inspect(serial):
    package = adb(serial, 'shell', 'dumpsys', 'package', PACKAGE)
    granted = {permission: bool(re.search(
        rf'android\.permission\.{permission}: granted=true(?:,|\s|$)', package
    )) for permission in PERMISSIONS}
    notification = adb(serial, 'shell', 'dumpsys', 'notification')
    live = notification.partition('Live notification listeners')[2].partition('Snoozed notification listeners')[0]
    allowed = notification.partition('Allowed notification listeners:')[2].partition('Approved uids')[0]
    special = {}
    for operation in ('WRITE_SETTINGS', 'SCHEDULE_EXACT_ALARM', 'MANAGE_EXTERNAL_STORAGE'):
        value = adb(serial, 'shell', 'cmd', 'appops', 'get', PACKAGE, operation)
        special[operation] = bool(re.search(rf'{operation}: allow(?:;|\s|$)', value))
    accessibility = adb(serial, 'shell', 'settings', 'get', 'secure', 'enabled_accessibility_services')
    assistant = adb(serial, 'shell', 'cmd', 'role', 'get-role-holders', '--user', '0', 'android.app.role.ASSISTANT')
    checks = {'notification_listener_allowed': LISTENER in allowed, 'notification_listener_live': LISTENER in live,
              'accessibility_registered': ACCESSIBILITY in accessibility.split(':'),
              'assistant_role': PACKAGE in assistant.splitlines()}
    return {'serial': serial, 'runtime_permissions': granted, 'special_appops': special, 'registration': checks,
            'passed': all(granted.values()) and all(special.values()) and all(checks.values()),
            'subject_started': False,
            'scope': 'Authorized research baseline; no signature AppFunctions permission grant and no runtime/model start'}


def provision(serial):
    adb(serial, 'shell', 'pm', 'path', PACKAGE)
    for permission in PERMISSIONS:
        adb(serial, 'shell', 'pm', 'grant', PACKAGE, 'android.permission.' + permission)
    for operation in ('WRITE_SETTINGS', 'SCHEDULE_EXACT_ALARM'):
        adb(serial, 'shell', 'cmd', 'appops', 'set', PACKAGE, operation, 'allow')
    # Test-device equivalent of the owner's Android All files access setting.
    # This is provisioning, never a tool exposed to a subject or a baseline.
    adb(serial, 'shell', 'cmd', 'appops', 'set', '--uid', PACKAGE, 'MANAGE_EXTERNAL_STORAGE', 'allow')
    value = adb(serial, 'shell', 'settings', 'get', 'secure', 'enabled_accessibility_services')
    components = [] if value in ('', 'null') else value.split(':')
    if ACCESSIBILITY not in components:
        components.append(ACCESSIBILITY)
        adb(serial, 'shell', 'settings', 'put', 'secure', 'enabled_accessibility_services', ':'.join(components))
    adb(serial, 'shell', 'settings', 'put', 'secure', 'accessibility_enabled', '1')
    adb(serial, 'shell', 'cmd', 'role', 'add-role-holder', '--user', '0', 'android.app.role.ASSISTANT', PACKAGE)
    adb(serial, 'shell', 'settings', 'put', 'secure', 'voice_interaction_service', PACKAGE + '/.assistant.AgentVoiceInteractionService')
    adb(serial, 'shell', 'cmd', 'notification', 'allow_listener', LISTENER, '0')
    deadline = time.monotonic() + 20
    while True:
        result = inspect(serial)
        if result['passed'] or time.monotonic() >= deadline:
            return result
        time.sleep(0.5)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--check-only', action='store_true')
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()
    if not re.fullmatch(r'[A-Za-z0-9._:-]+', args.serial):
        parser.error('invalid serial')
    result = inspect(args.serial) if args.check_only else provision(args.serial)
    encoded = json.dumps(result, ensure_ascii=False, indent=2)
    if args.output:
        with args.output.open('x', encoding='utf-8') as output:
            output.write(encoded + '\n')
    print(encoded)
    return 0 if result['passed'] else 2


if __name__ == '__main__':
    raise SystemExit(main())
