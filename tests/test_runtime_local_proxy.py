"""Local runtime control bypasses proxy settings without bypassing authentication."""
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import subprocess
import threading


ROOT = Path(__file__).resolve().parents[1]
TOKEN = 'fixture-runtime-token-12345678901234567890'


@contextmanager
def local_server(handler):
    server = ThreadingHTTPServer(('127.0.0.1', 0), handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield server
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=2)


def test_runtime_probe_control_and_status_use_authenticated_local_server_with_proxy_env():
    direct_requests = []
    proxy_requests = []

    class DirectHandler(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def send_json(self, status, value):
            encoded = json.dumps(value).encode()
            self.send_response(status)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(encoded)))
            self.end_headers()
            self.wfile.write(encoded)

        def do_GET(self):
            authorized = self.headers.get('Authorization') == 'Bearer ' + TOKEN
            direct_requests.append(('GET', self.path, authorized))
            if self.path == '/__probe__':
                self.send_json(401, {'error': 'authentication_required'})
            elif self.path == '/v1/status' and authorized:
                self.send_json(200, {'ready': True})
            else:
                self.send_json(401, {'error': 'authentication_required'})

        def do_POST(self):
            authorized = self.headers.get('Authorization') == 'Bearer ' + TOKEN
            body = json.loads(self.rfile.read(int(self.headers.get('Content-Length', '0'))))
            direct_requests.append(('POST', self.path, authorized))
            if self.path == '/v1/control' and authorized and body == {'operation': 'status'}:
                self.send_json(200, {'ok': True, 'operation': 'status'})
            else:
                self.send_json(401, {'error': 'authentication_required'})

    class ProxyHandler(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def fail(self):
            proxy_requests.append(self.command)
            self.send_response(502)
            self.send_header('Content-Length', '0')
            self.end_headers()

        do_GET = do_POST = fail

    source = (ROOT / 'scripts/initialize_agent.sh').read_text()
    probe = source[source.index('agent_api_up() {'):source.index('managed_runtime_pid() {')]
    control = source[source.index('agent_control() {'):source.index('echo "[5/6]')]
    status_start = source.index('HOST_STATUS="$(curl')
    status = source[status_start:source.index("python3 -c '", status_start)]
    with local_server(DirectHandler) as direct, local_server(ProxyHandler) as proxy:
        direct_url = f'http://127.0.0.1:{direct.server_port}'
        proxy_url = f'http://127.0.0.1:{proxy.server_port}'
        # Only the port changes. All curl flags and auth handling are the actual
        # shell functions; no startup, device control or model request runs.
        # Status needs to run after the two function checks, matching startup.
        functions = probe + control
        status_command = status
        harness = '''
set -Eeuo pipefail
if ! agent_api_up; then exit 31; fi
agent_control status
printf '\\n'
'''
        env = {**os.environ, 'TOKEN': TOKEN, 'OSA_CLIENT_PORT': str(direct.server_port), 'http_proxy': proxy_url, 'HTTP_PROXY': proxy_url,
               'https_proxy': proxy_url, 'HTTPS_PROXY': proxy_url,
               'all_proxy': proxy_url, 'ALL_PROXY': proxy_url, 'no_proxy': '', 'NO_PROXY': ''}
        result = subprocess.run(['bash', '-c', functions + harness + status_command + '\nprintf "%s\\n" "$HOST_STATUS"\n'],
                                env=env, text=True, capture_output=True, timeout=10, check=True)
    responses = [json.loads(line) for line in result.stdout.splitlines() if line]
    assert responses == [{'ok': True, 'operation': 'status'}, {'ready': True}]
    assert direct_requests == [('GET', '/__probe__', False), ('POST', '/v1/control', True),
                               ('GET', '/v1/status', True)]
    assert proxy_requests == []
    assert TOKEN not in result.stdout + result.stderr
