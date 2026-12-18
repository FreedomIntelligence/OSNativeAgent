import json
import subprocess
import pytest

from osnativeworld.benchmark.android_email_world import EmailAndroidWorldAdapter
from osnativeworld.benchmark.dynamic_world import MutationContext, MutationRequest, WorldExecutionError


def context():
    return MutationContext("email-dev", "episode-1", "receive-1", 1770000000000)


def complete_snapshot():
    return {"messages": [{"id": "m1", "subject": "Live data", "toRecipients": ["qmzhu@example.test"],
                          "labelIds": ["INBOX"], "resourceVersion": 1}], "drafts": [],
            "attachments": [], "operations": [], "world_events": [], "deliveries": [],
            "message_attachments": [], "state": [{"id": 1, "account": "qmzhu@example.test", "revision": 1, "epoch": "epoch-1"}]}


def test_missing_table_is_measurement_failure_not_empty_fact():
    broken = complete_snapshot()
    del broken["attachments"]
    with pytest.raises(WorldExecutionError, match="Incomplete"):
        EmailAndroidWorldAdapter.canonicalize(broken)
    snapshot = EmailAndroidWorldAdapter.canonicalize(complete_snapshot())
    assert snapshot["apps"]["email"]["attachments"] == {}
    assert snapshot["apps"]["email"]["attachments_rows"] == []


def test_duplicate_identity_is_rejected():
    broken = complete_snapshot()
    broken["messages"].append(dict(broken["messages"][0]))
    with pytest.raises(WorldExecutionError, match="Duplicate"):
        EmailAndroidWorldAdapter.canonicalize(broken)


@pytest.mark.parametrize("field", ["id", "subject", "toRecipients", "labelIds", "resourceVersion"])
def test_existing_message_cannot_omit_declared_measurement_fields(field):
    broken = complete_snapshot()
    del broken["messages"][0][field]
    with pytest.raises(WorldExecutionError, match="Incomplete Email measurement"):
        EmailAndroidWorldAdapter.canonicalize(broken)


@pytest.mark.parametrize("field,value", [
    ("id", 1), ("subject", None), ("toRecipients", "qmzhu@example.test"),
    ("toRecipients", [1]), ("labelIds", ["INBOX", None]),
    ("resourceVersion", True), ("resourceVersion", 1.0),
])
def test_existing_message_measurement_types_are_strict(field, value):
    broken = complete_snapshot()
    broken["messages"][0][field] = value
    with pytest.raises(WorldExecutionError, match="must be"):
        EmailAndroidWorldAdapter.canonicalize(broken)


@pytest.mark.parametrize("field", ["sha256", "size"])
def test_existing_attachment_cannot_omit_declared_fields(field):
    broken = complete_snapshot()
    attachment = {"id": "a1", "sha256": "ab" * 32, "size": 5}
    del attachment[field]
    broken["attachments"] = [attachment]
    with pytest.raises(WorldExecutionError, match="Incomplete Email measurement"):
        EmailAndroidWorldAdapter.canonicalize(broken)


@pytest.mark.parametrize("field,value", [("sha256", None), ("size", True), ("size", "5")])
def test_attachment_measurement_types_are_strict(field, value):
    broken = complete_snapshot()
    broken["attachments"] = [{"id": "a1", "sha256": "ab" * 32, "size": 5, field: value}]
    with pytest.raises(WorldExecutionError, match="must be"):
        EmailAndroidWorldAdapter.canonicalize(broken)


@pytest.mark.parametrize("table", sorted(EmailAndroidWorldAdapter.REQUIRED_TABLES))
def test_every_table_requires_object_rows(table):
    broken = complete_snapshot()
    broken[table] = ["unreadable row"]
    with pytest.raises(WorldExecutionError, match="must be an observed object"):
        EmailAndroidWorldAdapter.canonicalize(broken)


@pytest.mark.parametrize("field", ["id", "account", "revision", "epoch"])
def test_state_row_cannot_omit_actual_producer_fields(field):
    broken = complete_snapshot()
    del broken["state"][0][field]
    with pytest.raises(WorldExecutionError, match="Incomplete Email state row"):
        EmailAndroidWorldAdapter.canonicalize(broken)


@pytest.mark.parametrize("field,value", [("id", True), ("account", []), ("revision", "1"), ("epoch", None)])
def test_state_row_types_match_singleton_schema(field, value):
    broken = complete_snapshot()
    broken["state"][0][field] = value
    with pytest.raises(WorldExecutionError, match="must be"):
        EmailAndroidWorldAdapter.canonicalize(broken)


@pytest.mark.parametrize("state_rows", [[], [
    {"id": 1, "account": "qmzhu@example.test", "revision": 1, "epoch": "e1"},
    {"id": 2, "account": "other@example.test", "revision": 1, "epoch": "e2"},
]])
def test_state_requires_exactly_one_observed_row(state_rows):
    broken = complete_snapshot()
    broken["state"] = state_rows
    with pytest.raises(WorldExecutionError, match="exactly one"):
        EmailAndroidWorldAdapter.canonicalize(broken)


@pytest.mark.parametrize("version", [0, 2])
def test_message_version_must_agree_with_observed_mailbox_revision(version):
    broken = complete_snapshot()
    broken["messages"][0]["resourceVersion"] = version
    with pytest.raises(WorldExecutionError, match="resourceVersion"):
        EmailAndroidWorldAdapter.canonicalize(broken)


def test_observed_empty_mailbox_survives_serialized_export_without_defaults_or_mutation():
    observed = complete_snapshot()
    observed["messages"] = []
    observed["state"][0]["revision"] = 0
    encoded = json.dumps(observed)
    snapshot = EmailAndroidWorldAdapter.canonicalize(json.loads(encoded))["apps"]["email"]
    assert snapshot["messages"] == {}
    assert snapshot["messages_rows"] == []
    assert snapshot["world_events"] == []
    assert snapshot["deliveries"] == []
    assert snapshot["state"] == observed["state"][0]
    assert snapshot["state_rows"] == observed["state"]
    assert json.dumps(observed) == encoded


def test_contract_unreadable_is_measurement_failure(monkeypatch, tmp_path):
    monkeypatch.setattr(EmailAndroidWorldAdapter, "MEASUREMENT_CONTRACT", tmp_path / "absent-contract.json")
    with pytest.raises(WorldExecutionError, match="contract is missing or unreadable"):
        EmailAndroidWorldAdapter.canonicalize(complete_snapshot())


def test_contract_declarations_are_checked_even_when_table_has_no_rows(monkeypatch, tmp_path):
    contract = json.loads(EmailAndroidWorldAdapter.MEASUREMENT_CONTRACT.read_text())
    contract["required_fields"]["apps.email.attachments.<id>.size"] = "invented_type"
    contract_path = tmp_path / "bad-contract.json"
    contract_path.write_text(json.dumps(contract))
    monkeypatch.setattr(EmailAndroidWorldAdapter, "MEASUREMENT_CONTRACT", contract_path)
    with pytest.raises(WorldExecutionError, match="Unsupported Email measurement type"):
        EmailAndroidWorldAdapter.canonicalize(complete_snapshot())


def test_reader_applies_admitted_contract_field_additions_without_silent_defaults(monkeypatch, tmp_path):
    contract = json.loads(EmailAndroidWorldAdapter.MEASUREMENT_CONTRACT.read_text())
    contract["required_fields"]["apps.email.messages.<id>.threadId"] = "string"
    contract_path = tmp_path / "additional-field-contract.json"
    contract_path.write_text(json.dumps(contract))
    monkeypatch.setattr(EmailAndroidWorldAdapter, "MEASUREMENT_CONTRACT", contract_path)
    with pytest.raises(WorldExecutionError, match="threadId"):
        EmailAndroidWorldAdapter.canonicalize(complete_snapshot())


def test_mutation_scope_and_identity_are_checked_before_device_write():
    with pytest.raises(WorldExecutionError, match="target"):
        EmailAndroidWorldAdapter.compile_event(MutationRequest("apps.shopping.products.p1", "delete", {}), context(), 0)
    with pytest.raises(WorldExecutionError, match="conflicts"):
        EmailAndroidWorldAdapter.compile_event(MutationRequest("apps.email.messages.m1", "set", {"value": {"id": "m2"}}), context(), 0)
    event = EmailAndroidWorldAdapter.compile_event(MutationRequest("apps.email.messages.m1", "set", {"value": {"subject": "A"}}), context(), 0)
    assert event["message"]["id"] == "m1"
    assert event["eventId"] == "episode-1:receive-1:0"


def test_ambiguous_mutation_timeout_is_not_replayed():
    calls = []
    def failing(command, **kwargs):
        calls.append(command)
        raise subprocess.TimeoutExpired(command, 30)
    adapter = EmailAndroidWorldAdapter(serial="emulator-5554", process_runner=failing)
    with pytest.raises(WorldExecutionError, match="transport"):
        adapter._call("apply_event", {"type": "receive_message"})
    assert len(calls) == 1


def test_control_json_transport_preserves_unicode_punctuation():
    calls = []
    def success(command, **kwargs):
        calls.append(command)
        return subprocess.CompletedProcess(command, 0, 'Result: Bundle[{json={"ok":true}}]', '')
    adapter = EmailAndroidWorldAdapter(serial="emulator-5554", process_runner=success)
    assert adapter._call("apply_event", {"subject": "会议: A, B\n变更"}) == {"ok": True}
    assert "payload_b64:s:" in calls[0][-1]
    assert "会议" not in calls[0][-1]


def test_invalid_batch_is_rejected_before_any_write():
    calls = []
    adapter = EmailAndroidWorldAdapter(serial="emulator-5554", process_runner=lambda *a, **k: calls.append(a))
    mutations = [MutationRequest("apps.email.messages.m1", "set", {"value": {}}), MutationRequest("apps.email.messages.m2", "increment", {"value": 1})]
    with pytest.raises(WorldExecutionError):
        adapter.apply_batch(mutations, context())
    assert calls == []
