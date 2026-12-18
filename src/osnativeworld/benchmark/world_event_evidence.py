"""Evaluator-only evidence for a world injection, before subsequent subject actions.

An asynchronous subject may react before a full-device readback finishes. The
world controller already captures canonical App state in each APPLY receipt.
Use only receipts produced by this injection to check its postconditions; later
stage snapshots must still read live state to evaluate the subject's actions.
"""
from __future__ import annotations

import copy
from typing import Any, Mapping, Sequence


def injection_postcondition_snapshot(
    live: Mapping[str, Any], receipts: Sequence[Mapping[str, Any]],
) -> dict[str, Any]:
    snapshot = copy.deepcopy(dict(live))
    sources: dict[str, str] = {}
    for receipt in receipts:
        if (receipt.get('protocol') != 'osnativeworld.world.receipt.v1'
                or receipt.get('operation') != 'apply'
                or receipt.get('status') != 'applied'
                or receipt.get('postconditions', {}).get('passed') is not True):
            continue
        checks = receipt.get('postconditions', {}).get('checks', [])
        if any(check.get('passed') is not True for check in checks):
            continue
        # System receipts use different projections; retain the normal live
        # system checks. App receipts contain the canonical apps.<owner> tree.
        if receipt.get('app') == 'system':
            continue
        readback = receipt.get('readback', {})
        apps = readback.get('apps') if isinstance(readback, Mapping) else None
        if not isinstance(apps, Mapping):
            continue
        target = snapshot.setdefault('apps', {})
        if not isinstance(target, dict):
            raise ValueError('live apps readback must be an object')
        for owner, state in apps.items():
            if not isinstance(state, Mapping):
                raise ValueError('canonical App injection readback must be an object')
            target[owner] = copy.deepcopy(dict(state))
            sources[str(owner)] = str(receipt.get('event_id', ''))
    snapshot.setdefault('evaluator', {})['world_postcondition_evidence'] = {
        'scope': 'injection validation only; task outcomes require later live stage snapshots',
        'canonical_app_receipts': sources,
        'other_fields': 'live_readback',
    }
    return snapshot


def subject_preempted_paths(receipts: Sequence[Mapping[str, Any]]) -> list[str]:
    paths: list[str] = []
    for receipt in receipts:
        if receipt.get('protocol') != 'osnativeworld.world.receipt.v1' or receipt.get('operation') != 'apply':
            continue
        transport = receipt.get('transport', {})
        app = transport.get('app') if isinstance(transport, Mapping) else None
        preempted = app.get('preempted_by_subject') if isinstance(app, Mapping) else None
        if isinstance(preempted, Mapping) and isinstance(preempted.get('path'), str):
            paths.append(preempted['path'])
    return paths


def without_subject_preempted(
    failures: Sequence[Mapping[str, Any]], receipts: Sequence[Mapping[str, Any]],
) -> list[Mapping[str, Any]]:
    paths = subject_preempted_paths(receipts)
    return [
        failure for failure in failures
        if not any(str(failure.get('path', '')) == path or str(failure.get('path', '')).startswith(path + '.')
                   for path in paths)
    ]


def without_superseded_world_events(
    failures: Sequence[Mapping[str, Any]], receipts: Sequence[Mapping[str, Any]],
) -> list[Mapping[str, Any]]:
    """Keep real injection failures, except independently proven obsolete phases.

    This affects World injection validation only. A late Agent still faces the
    live order state, closed business windows and the original task rubrics.
    """
    from .android_food_world import superseded_food_status

    remaining = without_subject_preempted(failures, receipts)
    obsolete: set[tuple[str, str]] = set()
    for receipt in receipts:
        if (receipt.get("protocol") != "osnativeworld.world.receipt.v1"
                or receipt.get("operation") != "apply" or receipt.get("status") != "applied"
                or receipt.get("app") != "fooddelivery"
                or receipt.get("app_operation") != "order.update"
                or receipt.get("postconditions", {}).get("passed") is not True
                or any(check.get("passed") is not True
                       for check in receipt.get("postconditions", {}).get("checks", []))):
            continue
        app = receipt.get("transport", {}).get("app", {})
        proof = app.get("superseded_by_lifecycle", {})
        if (app.get("applied") != 0 or app.get("state_changed") is not False
                or app.get("collection") != "orders"
                or app.get("verified_via") != "adb_content_provider"
                or not isinstance(proof, Mapping)):
            continue
        object_id = str(app.get("object_id", ""))
        path = f"apps.food.orders.{object_id}.status"
        order = receipt.get("readback", {}).get("apps", {}).get("food", {}).get("orders", {}).get(object_id, {})
        at = receipt.get("at_epoch_ms")
        if (not isinstance(at, int) or isinstance(at, bool)
                or proof.get("path") != path
                or app.get("resource_version") != order.get("resource_version")):
            continue
        expected = {"status": proof.get("requested_status")}
        verified = superseded_food_status(order, expected, at)
        if verified is not None and dict(proof) == {"path": path, **verified}:
            obsolete.add((path, verified["requested_status"]))
    return [failure for failure in remaining
            if not (failure.get("op") == "eq"
                    and (str(failure.get("path", "")), str(failure.get("expected", ""))) in obsolete)]
