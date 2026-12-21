#!/usr/bin/env python3
"""Copy a run's raw trajectories and build training datasets.

    python scripts/export_trajectories.py --capture results/<evaluation|training>/<model>/<run>/capture \
        [--output results/trajectories/<model>/<run>] [--scene NAME ...] [--skip-pull] \
        [--task-results results.csv]

Works for both deployments: ondevice runs are pulled over adb, host runs are
copied from the worker's local archive. Writes <output>/raw/<scene>/
(requests, Session logs, side-call logs, bundle.json) and <output>/datasets/
(see osnativeworld.trajectory_sft), including datasets/tasks/<scene>/<task_id>/
with each task's agent sessions and its routing / memory / triage steps.
Ondevice records stay on the device until it is rebuilt; export before that.

--task-results: CSV with scene,task_id,score,evaluation_status[,note], used
when the run has no scores/tasks.csv (or to override it).
"""
import argparse
import json
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'src'))
from osnativeworld.trajectory_bundle import bundle_scene, scene_dirs
from osnativeworld.trajectory_sft import build_datasets


def default_output(capture: Path) -> Path:
    run = capture.parent
    return ROOT / 'results/trajectories' / run.parent.name / run.name


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--capture', required=True, type=Path, help='The run capture directory')
    parser.add_argument('--output', type=Path, help='Default: results/trajectories/<model>/<run>')
    parser.add_argument('--scene', action='append', help='Only these scenes')
    parser.add_argument('--skip-pull', action='store_true', help='Rebuild datasets from an existing raw/ copy')
    parser.add_argument('--adb', default='adb')
    parser.add_argument('--task-results', type=Path, help='CSV of task results for runs without scores')
    args = parser.parse_args(argv)
    capture = args.capture.resolve()
    output = (args.output or default_output(capture)).resolve()
    if not args.skip_pull:
        for scene, attempt, scene_dir in scene_dirs(capture, args.scene):
            manifest = bundle_scene(scene_dir, attempt, output / 'raw' / scene, adb=args.adb)
            print(json.dumps({k: manifest.get(k) for k in ('scene', 'deployment', 'serial', 'calls_indexed', 'calls_copied',
                                                            'components', 'session_logs_copied')}, ensure_ascii=False))
    stats = build_datasets(output, output / 'datasets', task_results=args.task_results)
    tasks = {f'{scene}/{task}': info for scene, scene_stats in stats['scenes'].items()
             for task, info in (scene_stats.get('tasks') or {}).items()}
    print(json.dumps({'output': str(output), 'files': stats['files'], 'tasks': len(tasks)}, ensure_ascii=False, indent=1))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
