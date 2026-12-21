#!/usr/bin/env python3
"""Run one task from the OS-native benchmark."""
import argparse
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parent
if not (ROOT / 'scripts').is_dir():
    ROOT = ROOT.parent
sys.path[:0] = [str(ROOT / 'scripts'), str(ROOT / 'src')]
from run_osnative_benchmark import main

if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--task', required=True, help='T025 or benchmark/scenarios/book_club_meetup/tasks/T025/task.json')
    args, remaining = parser.parse_known_args()
    task = args.task
    raise SystemExit(main(['task', task, *remaining]))
