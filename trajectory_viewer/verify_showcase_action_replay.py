#!/usr/bin/env python3
"""Read-only checks for continuous showcase captures; never computes a score."""
import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('directory', type=Path)
    parser.add_argument('--viewer-data', type=Path, required=True)
    parser.add_argument('--report', type=Path, required=True)
    args = parser.parse_args()
    out = args.directory
    read = lambda p: json.loads(p.read_text())
    replay = read(out / 'replay.json')
    lane = read(args.viewer_data)['lanes'][replay['lane']]
    report = read(args.report)
    snapshots = report['evidence']['evaluator_only_stage_snapshots']
    expected = snapshots[list(snapshots)[-1]]['apps']['smarthome']
    actual = read(out / 'final-state.json')['apps']['smarthome']
    checks = {}
    checks['complete'] = replay['complete'] is True
    checks['zero_model'] = replay['model_calls'] == 0
    checks['postcheck'] = read(out / 'postcheck.json')['verified'] is True
    checks['all_steps_captured'] = [f['step_index'] for f in replay['frames']] == list(range(1, len(lane['steps']) + 1))
    checks['frame_hashes'] = all(hashlib.sha256((out / f['image']).read_bytes()).hexdigest() == f['sha256'] for f in replay['frames'])
    checks['device_roster'] = set(actual['devices']) == set(expected['devices'])
    for key, row in expected['devices'].items():
        checks['device:' + key] = all(actual['devices'][key][field] == row[field] for field in ('state', 'status', 'resource_version'))
    checks['household_access'] = actual['household_device_access'] == expected['household_device_access']
    if replay['lane'] == 'native':
        # Replay execution time naturally differs. All business result fields,
        # including success codes, device values and versions, must still match.
        def normalized(value):
            if isinstance(value, list): return [normalized(v) for v in value]
            if isinstance(value, dict): return {k: normalized(v) for k, v in value.items() if k != 'updated_at'}
            return value
        for action in replay['actions']:
            if not action['source']['name'].startswith('app_'): continue
            step = lane['steps'][action['step_index'] - 1]
            old = json.loads(next(r['text'] for r in step['results'] if r['call_id'] == action['source']['call_id']))
            checks['app_return:' + action['source']['call_id']] = normalized(old['data']) == normalized(action['result']['data'])
        mapping = read(out / 'reference-map.json')
        def signature(body, historical=False):
            observation = {k: v for k, v in body['observation'].items() if k not in ('notification_handle', 'post_time')}
            monitor = body['monitor_id']
            if historical: monitor = mapping.get(monitor, monitor)
            return json.dumps([body['session_id'], monitor, body['source'], body['event_type'], body.get('package'), observation], sort_keys=True)
        live = Counter(signature(json.loads(line)['body']) for line in (out / 'live-events.jsonl').read_text().splitlines())
        old = Counter(signature(s['details'], True) for s in lane['steps'] if s['title'] == '收到系统事件')
        checks['recorded_monitor_events_delivered'] = not bool(old - live)
        missing_events = sum((old - live).values())
    else:
        checks['controller_cleanup'] = read(out / 'controller-cleanup.json')['ok'] is True
        checks['all_gui_actions'] = len(replay['actions']) == sum(s['kind'] == 'gui' for s in lane['steps'])
        missing_events = None
    result = dict(passed=all(checks.values()), checks=checks, missing_recorded_monitor_events=missing_events,
        model_calls=0, scoring=False, manifest_sha256=hashlib.sha256((out / 'replay.json').read_bytes()).hexdigest())
    target = out / 'verification.json'
    with target.open('x') as f: json.dump(result, f, ensure_ascii=False, indent=2)
    print(json.dumps(dict(passed=result['passed'], checks=len(checks), failed=[k for k,v in checks.items() if not v], missing_recorded_monitor_events=missing_events)))
    raise SystemExit(0 if result['passed'] else 1)

if __name__ == '__main__': main()
