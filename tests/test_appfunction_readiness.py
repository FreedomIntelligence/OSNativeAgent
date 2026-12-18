"""Reject a stale host AppFunction identity before benchmark initialization."""
import json
from types import SimpleNamespace

import pytest

from osnativeworld.benchmark.run_osnative_scenario_v2 import (
    OsnativeScenarioSubject,
    ScenarioV2RunnerError,
    _scan_tool_infrastructure_errors,
)


IDENTITY = {"device_id": "fixture-device", "state_instance_id": "fixture-state"}


def subject_with_bridge(bridge):
    calls = []
    status = {"ok": True, "android_connected": True, "accessibility_connected": True,
              "capability_catalog": {"ready": True}, "runtime": {"deployment": "host"},
              "device_identity": IDENTITY, "appfunctions_bridge": bridge}

    class Client:
        def status(self):
            calls.append("status")
            return SimpleNamespace(status_code=200, body=status)

        def control(self, *args, **kwargs):
            calls.append("control")
            raise AssertionError("identity rejection must precede state changes")

        def query(self, *args, **kwargs):
            calls.append("query")
            raise AssertionError("identity rejection must precede model calls")

    subject = OsnativeScenarioSubject(Client(), object(), timeout_s=1)

    def later_gate(**kwargs):
        calls.append("gui_readiness")
        raise RuntimeError("reached the next read-only admission gate")

    subject.check_gui_readiness = later_gate
    return subject, calls


@pytest.mark.parametrize("ready,uid", [
    (False, "2000"), (None, "2000"), ("true", "2000"), (1, "2000"),
    (True, "0"), (True, "10001"), (True, 2000), (True, None), (True, ""),
])
def test_host_rejects_unverified_shell_before_state_changes_or_queries(ready, uid):
    subject, calls = subject_with_bridge({"enabled": True, "serial": "emulator-fixture",
                                         "transport_ready": ready, "transport_uid": uid})
    with pytest.raises(ScenarioV2RunnerError, match="shell UID 2000"):
        subject.preflight(expected_serial="emulator-fixture", expected_device_identity=IDENTITY)
    assert calls == ["status"]
    assert subject.device_binding is None
    assert subject.initialization_started is False


def test_host_rejects_missing_identity_status():
    subject, calls = subject_with_bridge({"enabled": True, "serial": "emulator-fixture"})
    with pytest.raises(ScenarioV2RunnerError, match="shell UID 2000"):
        subject.preflight(expected_serial="emulator-fixture", expected_device_identity=IDENTITY)
    assert calls == ["status"]


def test_verified_host_identity_proceeds_to_the_next_gate():
    subject, calls = subject_with_bridge({"enabled": True, "serial": "emulator-fixture",
                                         "transport_ready": True, "transport_uid": "2000"})
    with pytest.raises(RuntimeError, match="next read-only admission gate"):
        subject.preflight(expected_serial="emulator-fixture", expected_device_identity=IDENTITY)
    assert calls == ["status", "gui_readiness"]
    assert subject.device_binding["verified"] is True
    assert subject.initialization_started is False


def test_shell_identity_does_not_replace_the_selected_device_gate():
    subject, calls = subject_with_bridge({"enabled": True, "serial": "other-device",
                                         "transport_ready": True, "transport_uid": "2000"})
    with pytest.raises(ScenarioV2RunnerError, match="runner targets"):
        subject.preflight(expected_serial="emulator-fixture", expected_device_identity=IDENTITY)
    assert calls == ["status"]


def write_tool_results(directory, results):
    rows = [{"session_id": "fixture-session", "event_type": "tool/result", "data": {
        "turn": 0, "step": step, "message": {"content": [{"type": "tool-result",
            "toolCallId": f"call-{step}", "isError": False,
            "content": [{"type": "text", "text": json.dumps(result)}]}]}}}
        for step, result in enumerate(results)]
    (directory / "tools.jsonl").write_text("".join(json.dumps(row) + "\n" for row in rows))


@pytest.mark.parametrize("code", ["ADB_SHELL_IDENTITY_REQUIRED", "ADB_TRANSPORT_UNAVAILABLE"])
def test_blocked_caller_transport_is_infrastructure_evidence_even_when_outer_is_error_is_false(tmp_path, code):
    write_tool_results(tmp_path, [{"status": "blocked", "backend": "ADB_SHELL_BRIDGE",
                                 "error": {"code": code, "retryable": False},
                                 "bridge": {"caller_identity": None, "transport_uid": "0"}}])
    assert _scan_tool_infrastructure_errors([tmp_path]) == [{
        "path": str((tmp_path / "tools.jsonl").resolve()), "line": 1,
        "session_id": "fixture-session", "turn": 0, "step": 0,
        "code": code, "backend": "ADB_SHELL_BRIDGE",
    }]


def test_success_and_subject_argument_errors_are_not_caller_transport_failures(tmp_path):
    write_tool_results(tmp_path, [
        {"status": "success", "backend": "ADB_SHELL_BRIDGE", "data": {"items": []},
         "bridge": {"caller_identity": "com.android.shell", "transport_uid": "2000"}},
        {"status": "failed", "error": {"code": "INVALID_ARGUMENT", "retryable": False}},
        {"status": "denied", "error": {"code": "PERMISSION_DENIED", "retryable": False}},
    ])
    assert _scan_tool_infrastructure_errors([tmp_path]) == []
