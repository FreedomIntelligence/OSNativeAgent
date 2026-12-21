"""Readable errors for the public OS-native commands; no device operations."""
from __future__ import annotations
import json


def device_failure(report):
    reasons = []
    if report.get('error'):
        reasons.append(str(report['error']))
    for row in report.get('checks', []):
        if row.get('verified') is not True:
            reason = row.get('error') or 'APK verification did not succeed'
            reasons.append(f"{row['package']}: {reason}")
    boundary = report.get('app_boundary', {})
    if boundary.get('error'):
        reasons.append('Launcher: ' + str(boundary['error']))
    if boundary.get('missing_roster_packages'):
        reasons.append('Missing required App launchers: ' + ', '.join(boundary['missing_roster_packages']))
    health = report.get('android_health', {})
    reasons.extend('Android: ' + str(error) for error in health.get('errors', []))
    if health.get('error'):
        reasons.append('Android: ' + str(health['error']))
    if not reasons:
        reasons.append('Verification returned no failure details; inspect the saved report')
    return '; '.join(reasons)


def execution_failure(report, after):
    reasons = []
    for flag, detail in [('environment_valid', 'environment_error'), ('user_actor_valid', 'user_actor_error'),
                         ('cleanup_valid', 'cleanup')]:
        if report.get(flag) is not True:
            value = report.get(detail)
            reasons.append(f'{flag}=false: ' + (json.dumps(value, ensure_ascii=False) if value else 'no detail reported'))
    if report.get('interrupted'):
        reasons.append('Execution interrupted')
    if report.get('subject_aborted') or report.get('result') != 'completed':
        reasons.append('Subject result: ' + str(report.get('result')))
        for node in report.get('node_results', []):
            if node.get('error'):
                reasons.append(f"{node.get('node_id', 'node')}: {node['error']}")
    measurement = report.get('measurement_export')
    if not isinstance(measurement, dict):
        reasons.append('Measurement export was not produced')
    elif measurement.get('verified') is not True:
        reasons.append('Measurement: ' + json.dumps(measurement, ensure_ascii=False))
    if after.get('verified') is not True:
        reasons.append('Device after execution: ' + device_failure(after))
    return '; '.join(reasons)
