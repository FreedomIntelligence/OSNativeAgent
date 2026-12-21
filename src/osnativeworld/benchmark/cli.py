"""Installed alias for the same scenario runner used by ``bash osnative run``.

The environment, Android Apps and task assets currently require a source
checkout. A standalone wheel is not a complete environment installation.
"""
from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[3]


def main(argv=None):
    script = ROOT / 'scripts/run_osnative_benchmark.py'
    if not script.is_file() or not (ROOT / 'benchmark/suite.json').is_file():
        print('OS-native requires the source repository with scripts/, benchmark/, '
              'apps/ and runtime/. A standalone Python wheel is insufficient. '
              'Follow setup-osnative.md in the source checkout.', file=sys.stderr)
        return 2
    args = list(sys.argv[1:] if argv is None else argv)
    # No arguments show usage; paid experiments require an explicit run scope.
    return subprocess.run([sys.executable, str(script), *(args or ['--help'])],
                          cwd=ROOT, check=False).returncode


if __name__ == '__main__':
    raise SystemExit(main())
