#!/usr/bin/env python3
"""Export paired model inputs and outputs from a local training archive."""
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'src'))
from osnativeworld.training_export import main


if __name__ == '__main__':
    raise SystemExit(main())
