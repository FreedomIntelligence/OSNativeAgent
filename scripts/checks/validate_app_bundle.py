#!/usr/bin/env python3
"""Validate an App bundle using the repository's offline admission contracts."""
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "src"))

from osnativeworld.app_bundle import main


if __name__ == "__main__":
    raise SystemExit(main())
