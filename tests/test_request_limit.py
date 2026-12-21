"""Request reservations share one budget across runtimes and Python actors."""
import threading
import time
from urllib import request, error
import pytest
from osnativeworld.request_limit import RequestGate, GateServer, limited_request


def test_gate_enforces_spacing_inflight_heartbeat_and_crash_expiry():
    now = [0.0]
    gate = RequestGate(60, 2, clock=lambda: now[0], lease_seconds=10)
    first = gate.operate('acquire')['lease']
    assert gate.operate('acquire')['wait_ms'] > 0
    now[0] = 1
    second = gate.operate('acquire')['lease']
    now[0] = 2
    assert 'lease' not in gate.operate('acquire')
    gate.operate('release', first)
    third = gate.operate('acquire')['lease']
    now[0] = 9
    gate.operate('renew', second)
    now[0] = 13
    assert third not in gate.leases or 'lease' in gate.operate('acquire')
    assert second in gate.leases
    now[0] = 20
    assert 'lease' in gate.operate('acquire')


def test_python_requests_hold_slot_and_never_use_environment_http_proxy(monkeypatch):
    with GateServer(60000, 1) as server:
        for key, value in server.environment.items():
            monkeypatch.setenv(key, value)
        monkeypatch.setenv('HTTP_PROXY', 'http://127.0.0.1:9')
        entered, release, second = threading.Event(), threading.Event(), threading.Event()

        def first():
            with limited_request():
                entered.set()
                assert release.wait(5)

        def other():
            with limited_request():
                second.set()

        one, two = threading.Thread(target=first), threading.Thread(target=other)
        one.start()
        assert entered.wait(5)
        two.start()
        assert not second.wait(.1)
        release.set()
        one.join(5)
        two.join(5)
        assert second.is_set()
        assert not server.gate.leases


def test_gate_rejects_missing_auth_and_client_fails_closed(monkeypatch):
    with GateServer(60, 1) as server:
        endpoint = server.environment['OSA_RATE_LIMIT_URL']
        opener = request.build_opener(request.ProxyHandler({}))
        with pytest.raises(error.HTTPError):
            opener.open(request.Request(endpoint + '/acquire', data=b'{}'), timeout=2)
        monkeypatch.setenv('OSA_RATE_LIMIT_URL', endpoint)
        monkeypatch.setenv('OSA_RATE_LIMIT_TOKEN', server.token)
    with pytest.raises(OSError):
        with limited_request():
            pytest.fail('An unavailable gate must not admit a provider request')
