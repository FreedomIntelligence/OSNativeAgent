#!/usr/bin/env python3
"""Summarize saved benchmark results without device or model requests."""
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'src'))
from osnativeworld.result_statistics import main

if __name__ == '__main__':
    raise SystemExit(main())
