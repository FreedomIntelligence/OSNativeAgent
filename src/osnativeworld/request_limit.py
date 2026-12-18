"""A loopback request gate shared by Python actors and all runtime workers."""
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import math
import os
import secrets
import threading
import time
from urllib import request
from urllib.parse import urlsplit


class RequestGate:
    def __init__(self, requests_per_minute, max_in_flight, *, clock=time.monotonic, lease_seconds=90):
        if (isinstance(requests_per_minute, bool) or not isinstance(requests_per_minute, (int, float))
                or not math.isfinite(requests_per_minute) or requests_per_minute <= 0):
            raise ValueError('requests_per_minute must be finite and positive')
        if isinstance(max_in_flight, bool) or not isinstance(max_in_flight, int) or max_in_flight < 1:
            raise ValueError('max_in_flight must be a positive integer')
        self.interval = 60 / requests_per_minute
        self.maximum = max_in_flight
        self.clock, self.ttl = clock, lease_seconds
        self.next_start = 0.0
        self.leases = {}
        self.lock = threading.Lock()

    def operate(self, operation, lease=None):
        with self.lock:
            now = self.clock()
            self.leases = {key: expiry for key, expiry in self.leases.items() if expiry > now}
            if operation == 'acquire':
                if len(self.leases) >= self.maximum or now < self.next_start:
                    return {'wait_ms': max(50, min(1000, math.ceil((self.next_start - now) * 1000)))}
                key = secrets.token_hex(24)
                self.leases[key] = now + self.ttl
                self.next_start = now + self.interval
                return {'lease': key}
            if operation == 'renew':
                if lease not in self.leases:
                    raise ValueError('expired_request_lease')
                self.leases[lease] = now + self.ttl
            elif operation == 'release':
                self.leases.pop(lease, None)
            else:
                raise ValueError('unknown_request_gate_operation')
            return {'ok': True}


class GateServer:
    def __init__(self, requests_per_minute, max_in_flight, *, port=0):
        self.gate = RequestGate(requests_per_minute, max_in_flight)
        self.token = secrets.token_urlsafe(32)
        self.instance_id = secrets.token_hex(16)
        owner = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                if self.headers.get('Authorization') != 'Bearer ' + owner.token:
                    self.send_error(403)
                    return
                try:
                    length = int(self.headers.get('Content-Length', '0'))
                    if not 0 <= length <= 4096:
                        raise ValueError('invalid_request_size')
                    body = json.loads(self.rfile.read(length) or b'{}')
                    result = owner.gate.operate(self.path.strip('/'), body.get('lease'))
                    payload = json.dumps(result).encode()
                    self.send_response(200)
                    self.send_header('Content-Type', 'application/json')
                    self.send_header('Content-Length', str(len(payload)))
                    self.end_headers()
                    self.wfile.write(payload)
                except (ValueError, TypeError, KeyError):
                    self.send_error(400)

        self.server = ThreadingHTTPServer(('127.0.0.1', port), Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)

    @property
    def environment(self):
        return {'OSA_RATE_LIMIT_URL': f'http://127.0.0.1:{self.server.server_port}',
                'OSA_RATE_LIMIT_TOKEN': self.token, 'OSA_RATE_LIMIT_ID': self.instance_id}

    def __enter__(self):
        self.thread.start()
        return self

    def __exit__(self, *args):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join()


@contextmanager
def limited_request():
    """Hold concurrency through body consumption. An unavailable gate fails closed."""
    endpoint = os.environ.get('OSA_RATE_LIMIT_URL')
    if not endpoint:
        yield
        return
    url = urlsplit(endpoint)
    if url.scheme != 'http' or url.hostname != '127.0.0.1' or url.path not in {'', '/'} or url.query or url.fragment or url.username:
        raise ValueError('Request gate must be a loopback HTTP origin')
    opener = request.build_opener(request.ProxyHandler({}))
    token = os.environ.get('OSA_RATE_LIMIT_TOKEN', '')

    def post(operation, lease=None):
        req = request.Request(endpoint.rstrip('/') + '/' + operation,
                              data=json.dumps({'lease': lease}).encode(),
                              headers={'Authorization': 'Bearer ' + token, 'Content-Type': 'application/json'})
        with opener.open(req, timeout=5) as response:
            return json.load(response)

    while True:
        value = post('acquire')
        if value.get('lease'):
            lease = value['lease']
            break
        time.sleep(max(.01, min(1, value['wait_ms'] / 1000)))
    stopped = threading.Event()

    def heartbeat():
        while not stopped.wait(20):
            try:
                post('renew', lease)
            except OSError:
                return

    thread = threading.Thread(target=heartbeat, daemon=True)
    thread.start()
    try:
        yield
    finally:
        stopped.set()
        thread.join(timeout=6)
        try:
            post('release', lease)
        except OSError:
            pass
