"""Source-bound, evaluator-only admission of verified external environment defects.

This is an explicit review, not automatic detection or a way to award success.
Subject planner/runtime failures remain part of the measured agent outcome.
"""
from __future__ import annotations

import copy

from .rubric_judge import resolve_citation

PROTOCOL = 'osnativeworld.task_environment_review.v1'
COMPONENTS = {'app_contract', 'world_delivery', 'device_transport', 'user_actor'}


def validate_environment_review(value, report, identity, task_ids):
    if value is None:
        return {}
    if not isinstance(value, dict) or value.get('protocol') != PROTOCOL:
        raise ValueError('Invalid task environment review protocol')
    for key in ('report_sha256', 'scenario_sha256'):
        if value.get(key) != identity[key]:
            raise ValueError('Environment review belongs to a different run: ' + key)
    if not isinstance(value.get('reviews'), list):
        raise ValueError('Environment review requires explicit reviews')
    admitted = {}
    for row in value['reviews']:
        if not isinstance(row, dict) or row.get('disposition') != 'environment_invalid':
            raise ValueError('Environment review can only exclude an invalid task, never award a pass')
        if row.get('component') not in COMPONENTS:
            raise ValueError('Subject runtime/planner defects are not external environment exclusions')
        if any(not isinstance(row.get(k), str) or not row[k].strip() for k in ('reviewer', 'reason')):
            raise ValueError('Environment review needs an identified reviewer and reason')
        ids = row.get('task_ids')
        if (not isinstance(ids, list) or not ids or any(not isinstance(t, str) or t not in task_ids for t in ids)
                or len(ids) != len(set(ids)) or any(t in admitted for t in ids)):
            raise ValueError('Environment review task scope is missing, unknown or duplicated')
        citations = row.get('report_citations')
        if not isinstance(citations, list) or not citations:
            raise ValueError('Environment exclusion requires saved report evidence')
        for pointer in citations:
            if resolve_citation(report, pointer) is None:
                raise ValueError('Environment citation refers to missing evidence')
        for task_id in ids:
            admitted[task_id] = copy.deepcopy(row)
    return admitted
