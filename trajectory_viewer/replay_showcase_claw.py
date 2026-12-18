#!/usr/bin/env python3
"""Replay saved MobileClaw handset actions with its pinned MobileWorld controller.

No planner or model calls. Non-phone planner records remain historical; every
display step gets a fresh capture of the actual foreground. Dedicated AVD only.
"""
import argparse, hashlib, importlib.util, json, os, subprocess, sys, time
from datetime import datetime, timezone
from contextlib import ExitStack
from pathlib import Path
from types import SimpleNamespace

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'src'))
os.environ['PYTHONPATH'] = str(ROOT / 'src') + (os.pathsep + os.environ['PYTHONPATH'] if os.environ.get('PYTHONPATH') else '')
from osnativeworld.benchmark.device_lease import BenchmarkDeviceLease
from osnativeworld.benchmark.installation import inspect_benchmark_installation
from osnativeworld.benchmark.gui_environment import GuiWorldTransport, temporarily_isolate_android_packages
from osnativeworld.benchmark.scenario_v2 import load_scenario_v2
from osnativeworld.benchmark.gui_common import frozen_phone_app_identities

SERIAL = 'emulator-5570'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--frozen-root', type=Path, required=True)
    parser.add_argument('--case-root', type=Path, required=True)
    parser.add_argument('--viewer-data', type=Path, required=True)
    parser.add_argument('--stop-after-step', type=int, help='Capture a declared prefix only; never claim full-scene replay')
    args = parser.parse_args()
    frozen = args.frozen_root.resolve()
    out = args.output.resolve()
    out.mkdir(parents=True, exist_ok=False)
    def save(name, value):
        (out / name).write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n')
    def adb(*argv, binary=False):
        return subprocess.check_output(['adb', '-s', SERIAL, *argv], text=not binary, timeout=60)
    assert adb('emu', 'avd', 'name').splitlines()[0] == 'TrajectoryReplay_API37_20261010'
    source = frozen / 'relatedwork/MobileWorld'
    sys.path.insert(0, str(source / 'src'))
    path = frozen / 'src/osnativeworld/benchmark/mobileworld_phone.py'
    spec = importlib.util.spec_from_file_location('showcase_frozen_mobileworld_phone', path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    def frozen_module(name, relative):
        location = frozen / relative
        definition = importlib.util.spec_from_file_location(name, location)
        loaded = importlib.util.module_from_spec(definition)
        definition.loader.exec_module(loaded)
        return loaded
    public_ui = frozen_module('showcase_public_ui', 'src/osnativeworld/runtimes/mobileclaw/public_ui.py')
    node_click = frozen_module('showcase_node_click', 'src/osnativeworld/runtimes/mobileclaw/node_click.py')
    save('controller-sources.json', {str(p.relative_to(frozen)): hashlib.sha256(p.read_bytes()).hexdigest()
        for p in [path, *source.rglob('*.py')]})
    case = args.case_root.resolve()
    scenario = load_scenario_v2(case / 'scenario.json')
    raw = json.loads((case / 'scenario.json').read_text())
    lane = json.loads(args.viewer_data.read_text())['lanes']['claw']
    source_rows = [json.loads(line) for line in (case / 'subject/trajectory.jsonl').read_text().splitlines()]
    saved_trees = {row['data']['tree_id']: row['data'] for row in source_rows if row['event_type'] == 'public_ui_tree'}
    class CaptureTrace:
        def record(self, event_type, **data):
            with (out / 'public-ui-trees.jsonl').open('a') as f:
                f.write(json.dumps(dict(event_type=event_type, data=data), ensure_ascii=False) + '\n')
    capture_trace = CaptureTrace()
    journal = dict(protocol='showcase.action-replay.v1', scene='home_repair', lane='claw',
        model_calls=0, scoring=False, source_report_sha256=lane['report_sha256'],
        scenario_sha256=lane['scenario_sha256'],
        apk_sha256=hashlib.sha256((ROOT / 'apps/smarthome/app/build/outputs/apk/debug/app-debug.apk').read_bytes()).hexdigest(),
        scope='Saved model phone actions through pinned MobileWorld controller and node resolver; observation-local node references rebound by exact public resource identity. Off-phone planner records are historical. No observer navigation.',
        initial_foreground='Android launcher', frames=[], actions=[], complete=False)
    phone = None
    isolation = None
    stack = ExitStack()
    with BenchmarkDeviceLease.acquire(serial=SERIAL, run_id=out.name, runner='claw-action-replay'):
        try:
            admission = inspect_benchmark_installation(serial=SERIAL)
            save('admission.json', admission)
            assert admission['verified']
            isolation = stack.enter_context(temporarily_isolate_android_packages(serial=SERIAL))
            save('isolation.json', isolation)
            world = GuiWorldTransport(case_id='home_repair', session_id='osa_showcase_claw_20261010', serial=SERIAL, reset_all_scoped_apps=True)
            world.reset(raw['initial_scene'])
            save('initialization.json', world.receipts)
            save('initial-state.json', world.readback())
            check = inspect_benchmark_installation(serial=SERIAL)
            save('postreset-admission.json', check)
            assert check['verified']
            phone = module.MobileWorldPhone(source_root=source, serial=SERIAL, adb_path='adb',
                artifact_dir=out / 'controller', app_directory=frozen_phone_app_identities())
            # Same instance-local public launcher aliases used by the saved
            # RoutedMobileClawSubject (gui_routing.py), not action substitution.
            helper_path = case / 'phone-helper.json'
            helper = json.loads(helper_path.read_text())
            for row in helper['public_app_directory']:
                phone._module.APP_LOWER_DICT[row['launcher_label'].lower()] = row['package']
            size = helper['health_check']['response']
            assert phone.display_size() == (size['width'], size['height'])
            save('public-launcher-aliases.json', dict(source_sha256=hashlib.sha256(helper_path.read_bytes()).hexdigest(),
                aliases=helper['public_app_directory'], display_size=phone.display_size()))
            save('controller-admission.json', phone.prepare())
            # Declared starting foreground; navigation after here is source actions only.
            adb('shell', 'input', 'keyevent', 'KEYCODE_HOME')
            time.sleep(1)
            for node in scenario.timeline:
                world.advance_user_time(node.at_ms)
                if hasattr(node, 'injections'):
                    world.inject(node.injections, at_ms=node.at_ms)
                save('world-receipts.json', world.receipts)
                for step in [s for s in lane['steps'] if s['stage'] == node.node_id]:
                    number = step['index']
                    if args.stop_after_step and number > args.stop_after_step:
                        break
                    if step['kind'] == 'gui':
                        action = step['details']['action']
                        requested = json.loads(step['model_output'].rsplit('Action:', 1)[1].strip())
                        # Recreate the baseline's current public observation and
                        # fresh-target check. Old node IDs are observation-local;
                        # old pixel centers are not the saved model's node action.
                        current = public_ui.capture_ui_tree(phone, display_size=phone.display_size(),
                            model_size=(864, 1920), trace=capture_trace)
                        assert current['available'], 'Current public UI unavailable'
                        reference = None
                        if 'node_id' in requested:
                            old_tree = saved_trees[requested['tree_id']]
                            old_node = next(n for n in old_tree['nodes'] if n['id'] == requested['node_id'])
                            identity_keys = ('package', 'resource-id', 'class', 'text', 'content-desc')
                            assert old_node.get('resource-id'), 'Saved target has no stable public identity'
                            matches = [n for n in current['nodes'] if all(n.get(k) == old_node.get(k) for k in identity_keys)]
                            assert len(matches) == 1, (number, 'Saved target missing/ambiguous', old_node['resource-id'])
                            target = matches[0]
                            if old_node.get('checkable'):
                                assert target.get('checked') == old_node.get('checked'), (number, 'Target state diverged')
                            rebound = dict(action_type=requested['action_type'], tree_id=current['tree_id'], node_id=target['id'])
                            resolved, selected = node_click.resolve_node_click(rebound, current)
                            fresh = public_ui.capture_ui_tree(phone, display_size=phone.display_size(),
                                model_size=(864, 1920), trace=capture_trace)
                            node_click.verify_node_unchanged(selected, current, fresh)
                            from mobile_world.agents.implementations.general_e2e_agent import parse_response_to_action
                            action = parse_response_to_action(json.dumps(resolved), *phone.display_size(),
                                scale_factor=(current['width'], current['height']))
                            reference = dict(requested=requested, source_node=old_node, rebound=rebound, current_node=target)
                        if action['action_type'] == 'wait':
                            time.sleep(1)
                            receipt = {'ok': True, 'route': 'mobileworld_wait', 'seconds': 1}
                        else:
                            receipt = phone.execute(SimpleNamespace(**action))
                        journal['actions'].append({'step_index': number, 'source': step['details']['action'],
                            'executed_action': action, 'node_reference': reference, 'result': receipt})
                        save('replay.json', journal)
                        assert receipt['ok'], (number, receipt)
                        time.sleep(1)
                        # Presentation capture only: wait for the same public UI
                        # across three samples, without issuing another action.
                        previous, stable = None, 0
                        for attempt in range(20):
                            tree = public_ui.capture_ui_tree(phone, display_size=phone.display_size(),
                                model_size=(864, 1920), trace=capture_trace)
                            assert tree['available'], 'Cannot verify settled UI'
                            signature = json.dumps(tree['nodes'], sort_keys=True)
                            stable = stable + 1 if signature == previous else 1
                            previous = signature
                            if stable >= 3:
                                break
                            time.sleep(.5)
                        assert stable >= 3, 'UI did not settle before screenshot'
                        save(f'step-{number:03}-settled-ui.json', tree)
                    image = adb('exec-out', 'screencap', '-p', binary=True)
                    assert image.startswith(b'\x89PNG\r\n\x1a\n')
                    filename = f'step-{number:03}.png'
                    (out / filename).write_bytes(image)
                    journal['frames'].append(dict(step_index=number, image=filename,
                        sha256=hashlib.sha256(image).hexdigest(), source=step['source'], state={}, resource_version=None,
                        captured_at=datetime.now(timezone.utc).isoformat()))
                    save('replay.json', journal)
                    print(number, step['title'], flush=True)
                if args.stop_after_step and journal['frames'] and journal['frames'][-1]['step_index'] >= args.stop_after_step:
                    break
            save('final-state.json', world.readback())
            save('controller-cleanup.json', phone.close())
            phone = None
            stack.close()
            save('isolation.json', isolation)
            postcheck = inspect_benchmark_installation(serial=SERIAL)
            save('postcheck.json', postcheck)
            assert postcheck['verified']
            expected = args.stop_after_step or len(lane['steps'])
            assert len(journal['frames']) == expected
            journal['complete'] = not bool(args.stop_after_step)
            journal['prefix_complete'] = bool(args.stop_after_step)
            journal['stop_after_step'] = args.stop_after_step
            save('replay.json', journal)
        except BaseException as exc:
            save('failure.json', dict(error=str(exc), completed_steps=len(journal['frames']), model_calls=0))
            raise
        finally:
            try:
                if phone:
                    save('controller-cleanup.json', phone.close())
            finally:
                stack.close()
                if isolation:
                    save('isolation.json', isolation)


if __name__ == '__main__':
    main()
