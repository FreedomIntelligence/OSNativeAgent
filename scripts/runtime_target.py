"""Read the local host runtime binding before changing a selected phone."""
import argparse
import json
from pathlib import Path
import sys
from urllib import error, request

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'src'))
from osnativeworld.benchmark.osnative_live import default_runtime_state_root, resolve_runtime_state_root
from osnativeworld.runtime_endpoints import client_url


def require_runtime_target(serial, state_dir=None):
    state_dir = resolve_runtime_state_root(state_dir) if state_dir else default_runtime_state_root()
    token_path = state_dir / 'agent-client.token'
    headers = {'Accept': 'application/json'}
    if token_path.is_file():
        headers['Authorization'] = 'Bearer ' + token_path.read_text().strip()
    opener = request.build_opener(request.ProxyHandler({}))
    try:
        with opener.open(request.Request(client_url() + '/v1/status', headers=headers), timeout=3) as response:
            status = json.load(response)
    except error.HTTPError as exc:
        if exc.code in (401, 403):
            raise ValueError('A host runtime is listening, but its binding cannot be authenticated; use its own checkout to stop or inspect it') from exc
        raise ValueError(f'Host runtime could not report its device binding (HTTP {exc.code})') from exc
    except error.URLError as exc:
        if isinstance(exc.reason, ConnectionRefusedError):
            return  # No runtime is listening; startup may create one.
        raise ValueError('Cannot read the local host runtime binding') from exc
    target = status.get('appfunctions_bridge', {}).get('serial')
    if target != serial:
        raise ValueError(f'Host runtime is bound to {target or "an unknown device"}, not {serial}; stop that runtime explicitly before switching devices')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--state-dir', type=Path)
    args = parser.parse_args()
    require_runtime_target(args.serial, args.state_dir)


if __name__ == '__main__':
    try:
        main()
    except (ValueError, OSError) as exc:
        raise SystemExit(str(exc))
