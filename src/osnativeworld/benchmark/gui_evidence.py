"""Source-addressed GUI observations for the same outcome rules as native calls.

Only saved observation receipts enter this adapter. App fixtures and model prose
cannot become observations; missing Android times or image hashes stay unknown.
"""
from __future__ import annotations

from collections.abc import Mapping
import re


def gui_observation_calls(trajectory):
    records = trajectory.get('records')
    if not isinstance(records, list):
        return []
    calls, seen = [], {}
    conflicts = set()
    for index, row in enumerate(records):
        if not isinstance(row, Mapping) or row.get('event_type') != 'observation':
            continue
        seq, data = row.get('seq'), row.get('data')
        if type(seq) is not int or not isinstance(data, Mapping):
            continue
        if seq in seen:
            if seen[seq] != row:
                conflicts.add(seq)
            continue
        seen[seq] = row
        at = data.get('observed_at_ms')
        if type(at) is not int or at <= 0:
            continue  # Host logging time cannot locate a simulated-phone event.
        packages, texts = data.get('package_names'), data.get('visible_texts')
        if (not isinstance(packages, list) or not all(isinstance(p, str) for p in packages)
                or not isinstance(texts, list) or not all(isinstance(t, str) for t in texts)):
            continue
        digest = data.get('screenshot_sha256')
        images = [{'attachmentId': 'sha256:' + digest, 'mediaType': 'image/png'}] if (
            isinstance(digest, str) and re.fullmatch('[a-f0-9]{64}', digest)
        ) else []
        if images and isinstance(data.get('image_archive_path'), str):
            images[0]['archive_path'] = data['image_archive_path']
        calls.append({'name': 'gui_observation', 'call_id': f'gui-observation:{seq}', 'session_id': None,
            'at_ms': at, 'result_at_ms': at, 'completed': True, 'arguments': {},
            'results': [{'observed_packages': packages, 'visible_texts': texts}], 'images': images,
            'source_path': f'evaluator.scenario_trajectory.records.{index}', 'source_seq': seq,
            'evidence_adapter': 'osnativeworld.gui_observation.v1'})
    return [call for call in calls if call['source_seq'] not in conflicts]


def gui_answer_coverage(trajectory):
    from .notification_evidence import trace_delivery_evidence
    evidence = trace_delivery_evidence(trajectory)
    for row in evidence['deliveries']:
        start, end = row.get('delivery_started_at_ms'), row.get('delivery_completed_at_ms')
        if type(start) is not int or type(end) is not int or not 0 < start <= end:
            return False
    return evidence['complete']
