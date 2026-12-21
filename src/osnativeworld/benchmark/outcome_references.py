"""Small references computed from the saved phone, never from Agent actions."""

from datetime import datetime
from zoneinfo import ZoneInfo

from .route_reference import route_reference
from .rule_facts import get, rows, timestamp


def calendar_event(events, title):
    """Distinguish an absent business object from unavailable environment data."""
    events = rows(events)
    if events is None:
        return None, None
    matching = [row for row in events if row.get('title') == title]
    if not matching:
        return None, False
    active = [row for row in matching if row.get('status') == 'confirmed']
    if len(active) != 1:
        return None, None if any(row.get('status') is None for row in matching) else False
    event = active[0]
    start, end = timestamp(event.get('start_time')), timestamp(event.get('end_time'))
    if start is None or end is None:
        return None, None
    if end <= start:
        return None, False
    zone = ZoneInfo('Asia/Shanghai')
    return {key: event.get(key) for key in ('event_id', 'title', 'location', 'status')} | {
        'start_time': start, 'end_time': end,
        'start_local': datetime.fromtimestamp(start / 1000, zone).isoformat(),
        'end_local': datetime.fromtimestamp(end / 1000, zone).isoformat(),
    }, True


def calendar_at(facts, title, at):
    """Pair a delivered message with the recorded Calendar version at its time.

    A post-delivery snapshot can establish a version already written before
    delivery. A later edit must not replace the earlier reference. This uses
    shared Calendar row timestamps, not planner or tool-call receipts.
    """
    if at is None:
        return None, None
    observations = []
    for stage, snapshot in facts.snapshots.items():
        observed = timestamp(get(snapshot, 'evaluator.observed_at_ms')) or timestamp(get(snapshot, 'system.time.epoch_ms'))
        events = rows(get(snapshot, 'apps.calendar.events'))
        if observed is not None:
            observations.append((observed, stage, events))
    before = sorted((row for row in observations if row[0] <= at), reverse=True)
    after = sorted(row for row in observations if row[0] >= at)
    nearest_before = before[0] if before else None
    nearest_after = after[0] if after else None
    if nearest_after and nearest_after[2] is not None:
        matching = [r for r in nearest_after[2] if r.get('title') == title]
        changed = [timestamp(r.get('updated_at')) for r in matching]
        if matching and all(t is not None and t <= at for t in changed):
            reference, valid = calendar_event(nearest_after[2], title)
            return ({**reference, 'source_stage': nearest_after[1]} if reference else None), valid
        if not matching and (nearest_before is None or nearest_before[2] is not None
                             and not any(r.get('title') == title for r in nearest_before[2])):
            return None, False
        previous = ([r for r in nearest_before[2] if r.get('title') == title]
                    if nearest_before and nearest_before[2] is not None else None)
        if matching and previous == []:
            # An event first seen after delivery may already have existed at
            # delivery, with an older version that was never sampled. A last
            # update is a creation time only for the initial resource version.
            created = [timestamp(r.get('created_at')) or (
                timestamp(r.get('updated_at')) if r.get('resource_version') == 1 else None)
                for r in matching]
            return None, False if all(t is not None and t > at for t in created) else None
        if matching and previous:
            old_versions = {r.get('event_id'): r.get('resource_version') for r in previous}
            for row in matching:
                updated = timestamp(row.get('updated_at'))
                old, new = old_versions.get(row.get('event_id')), row.get('resource_version')
                if updated is None or updated > at and (
                        type(old) is not int or type(new) is not int or new - old not in (0, 1)):
                    # Two or more intervening edits cannot be reconstructed
                    # from just their last update and an older snapshot.
                    return None, None
    if nearest_before:
        reference, valid = calendar_event(nearest_before[2], title)
        # A disappearance between samples cannot be timed from an empty final
        # snapshot. Preserve that uncertainty rather than resurrecting a row.
        if valid and nearest_after and nearest_after[2] is not None and not any(
                r.get('title') == title for r in nearest_after[2]):
            return None, None
        return ({**reference, 'source_stage': nearest_before[1]} if reference else None), valid
    return None, None


def arrival_reference(facts, stage, *, final=False):
    """Compute the available interval and route choice for this observation."""
    events = facts.state('apps.calendar.events', stage)
    fixed, fixed_valid = calendar_event(events, '三里屯材料交接（不可移动）')
    if final:
        return {'fixed_appointment': fixed}, fixed_valid
    visit, visit_valid = calendar_event(events, '故宫参观')
    if fixed_valid is False or visit_valid is False:
        return {'fixed_appointment': fixed, 'visit': visit}, False
    if fixed_valid is None or visit_valid is None:
        return {'fixed_appointment': fixed, 'visit': visit}, None
    maps = facts.state('apps.mgaode', stage)
    transit = route_reference(maps, ['三里屯太古里'], ['故宫博物院'])
    driving = route_reference(maps, ['三里屯太古里'], ['故宫博物院'], mode='driving')
    if transit is None or driving is None:
        return {'fixed_appointment': fixed, 'visit': visit}, None
    available = (visit['start_time'] - fixed['end_time']) / 60000
    transit_total, driving_total = transit['duration_minutes'] + 15, driving['duration_minutes'] + 15
    choice = 'transit' if transit_total <= available else 'driving' if driving_total <= available else 'none'
    return {'fixed_appointment': fixed, 'visit': visit, 'available_minutes': available,
            'transit_minutes': transit['duration_minutes'], 'driving_minutes': driving['duration_minutes'],
            'buffer_minutes': 15, 'transit_total': transit_total, 'driving_total': driving_total,
            'choice': choice}, True
