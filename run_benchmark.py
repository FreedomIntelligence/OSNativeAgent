#!/usr/bin/env python3
"""Run all registered scenes, or one complete scene."""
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
    parser.add_argument('--scene', help='Optional scene name; otherwise run all 16 scenes')
    args, remaining = parser.parse_known_args()
    raise SystemExit(main(['scene', args.scene, *remaining] if args.scene else ['all', *remaining]))
