"""Behavior checks for the shared email search service and its canonical schema."""
from __future__ import annotations

import json
import sqlite3
from pathlib import Path
from concurrent.futures import ThreadPoolExecutor

import pytest

from osnativeworld.email_search import EmailSearchStore, SearchError, execute_search

ROOT = Path(__file__).resolve().parents[1]


def message(message_id="m1", **changes):
    value = {
        "message_id": message_id,
        "thread_id": "thread-" + message_id,
        "folder": "inbox",
        "sender": "alice@example.com",
        "recipients": ["me@example.com"],
        "subject": "项目预算",
        "body": "请检查项目预算。",
        "attachments": [],
        "received_at_ms": 1000,
    }
    value.update(changes)
    return value


@pytest.fixture
def store(tmp_path):
    return EmailSearchStore(tmp_path / "mail.sqlite")


def ids(result):
    return [item["message_id"] for item in result["items"]]


def test_empty_query_lists_sorted_nontrash_and_unseen_mailbox_is_read_only(store):
    store.upsert_message("me", message("a", received_at_ms=3))
    store.upsert_message("me", message("b", received_at_ms=3, folder="drafts"))
    store.upsert_message("me", message("c", received_at_ms=2, folder="sent"))
    store.upsert_message("me", message("hidden", received_at_ms=9, folder="trash"))
    assert ids(store.search("me", {})) == ["b", "a", "c"]
    assert ids(store.search("me", {"folder": "trash"})) == ["hidden"]
    assert store.search("unseen", {}) == {"items": [], "next_cursor": None, "mailbox_revision": 0}
    with sqlite3.connect(store.path) as connection:
        assert connection.execute(
            "SELECT COUNT(*) FROM mailboxes WHERE mailbox_id='unseen'"
        ).fetchone()[0] == 0


@pytest.mark.parametrize("query", ["项", "项目", "项目预算", "预算  项", "预算\n项目"])
def test_one_and_two_character_chinese_terms_and_and_semantics(store, query):
    store.upsert_message("me", message("found"))
    store.upsert_message("me", message("unrelated", subject="旅行", body="机票"))
    assert ids(store.search("me", {"query": query})) == ["found"]


def test_nfkc_casefold_matches_content_recipient_and_exact_sender_filter(store):
    store.upsert_message("me", message(
        "found", sender="ALICE@EXAMPLE.COM", recipients=["ＴＥＡＭ@example.com"],
        subject="ＳＴＲＡＳＳＥ budget", body="Straße résumé",
    ))
    assert ids(store.search("me", {"query": "strasse RÉSUMÉ"})) == ["found"]
    assert ids(store.search("me", {"query": "team@example.com"})) == ["found"]
    assert ids(store.search("me", {"sender": "alice@example.com"})) == ["found"]
    assert ids(store.search("me", {"sender": "alice"})) == []


def test_attachment_filename_is_searchable_and_attachment_presence_is_filtered(store):
    store.upsert_message("me", message(
        "pdf", subject="report", body="see attached",
        attachments=[{"filename": "季度预算.PDF", "mime_type": "application/pdf"}],
    ))
    store.upsert_message("me", message("plain", subject="预算", body="budget", received_at_ms=2))
    assert ids(store.search("me", {"query": "季度预算.pdf", "has_attachment": True})) == ["pdf"]
    assert ids(store.search("me", {"query": "预算", "has_attachment": False})) == ["plain"]
    assert ids(store.search("me", {"query": "application/pdf"})) == []


@pytest.mark.parametrize("query", [
    "foo%bar", "under_score", 'quote"x', "abc OR xyz", "x';DROP", "%bar", "all*stars",
])
def test_query_is_literal_not_sql_like_or_fts_syntax(store, query):
    store.upsert_message("me", message("literal", subject="literal", body=query))
    other_body = "abc xyz" if query == "abc OR xyz" else "fooXbar underXscore abc xyz"
    store.upsert_message("me", message("other", subject="plain", body=other_body))
    assert ids(store.search("me", {"query": query})) == ["literal"]


def test_nul_does_not_truncate_candidates_or_bypass_exact_terms(store):
    store.upsert_message("me", message("literal", body="before\x00needle fo\x00o"))
    assert ids(store.search("me", {"query": "needle"})) == ["literal"]
    assert ids(store.search("me", {"query": "fo\x00o"})) == ["literal"]
    assert ids(store.search("me", {"query": "foo"})) == []


def test_mailbox_isolation_even_when_message_ids_and_search_text_overlap(store):
    store.upsert_message("alice", message("same"))
    store.upsert_message("bob", message("same", subject="private", body="bob secret"))
    assert ids(store.search("alice", {"query": "项目"})) == ["same"]
    assert ids(store.search("alice", {"query": "secret"})) == []
    assert ids(store.search("bob", {"query": "项目"})) == []
    assert store.delete_message("alice", "same")
    assert ids(store.search("bob", {"query": "secret"})) == ["same"]


def test_upsert_and_delete_update_search_immediately_and_persist_on_reopen(store):
    initial = store.upsert_message("me", message("mutable", body="oldtoken"))
    assert ids(store.search("me", {"query": "oldtoken"})) == ["mutable"]
    revised = store.upsert_message("me", message("mutable", body="newtoken"))
    assert revised > initial
    assert ids(store.search("me", {"query": "oldtoken"})) == []
    reopened = EmailSearchStore(store.path)
    assert ids(reopened.search("me", {"query": "newtoken"})) == ["mutable"]
    assert reopened.delete_message("me", "mutable") is True
    assert ids(store.search("me", {"query": "newtoken"})) == []
    revision = store.search("me", {})["mailbox_revision"]
    assert store.delete_message("me", "missing") is False
    assert store.search("me", {})["mailbox_revision"] == revision


def test_folder_move_changes_default_and_explicit_search(store):
    store.upsert_message("me", message("m"))
    assert ids(store.search("me", {})) == ["m"]
    store.upsert_message("me", message("m", folder="trash"))
    assert ids(store.search("me", {})) == []
    assert ids(store.search("me", {"query": "预算", "folder": "trash"})) == ["m"]


def test_keyset_pagination_handles_same_timestamp_without_duplicates_and_reopen(store):
    for index in range(12):
        store.upsert_message("me", message(f"m{index:02}", received_at_ms=index // 4))
    request = {"query": "项目", "limit": 3}
    seen = []
    result = store.search("me", request)
    revision = result["mailbox_revision"]
    while True:
        seen.extend(ids(result))
        if result["next_cursor"] is None:
            break
        store = EmailSearchStore(store.path)
        result = store.search("me", {**request, "cursor": result["next_cursor"]})
        assert result["mailbox_revision"] == revision
    assert seen == [f"m{index:02}" for index in reversed(range(12))]
    assert len(set(seen)) == 12


def test_equivalent_normalized_query_accepts_same_cursor(store):
    for index in range(3):
        store.upsert_message("me", message(str(index), body="FOO bar"))
    first = store.search("me", {"query": "ＦＯＯ bar", "limit": 1})
    second = store.search("me", {
        "query": " bar  foo foo ", "limit": 1, "cursor": first["next_cursor"],
    })
    assert ids(second) == ["1"]


@pytest.mark.parametrize("mutation", ["new_mail", "update", "delete", "reset"])
def test_world_changes_invalidate_existing_cursor(store, mutation):
    store.upsert_message("me", message("a"))
    store.upsert_message("me", message("b"))
    first = store.search("me", {"limit": 1})
    if mutation == "new_mail":
        store.upsert_message("me", message("new", received_at_ms=9999))
    elif mutation == "update":
        store.upsert_message("me", message("a", body="changed"))
    elif mutation == "delete":
        store.delete_message("me", "a")
    else:
        store.reset_mailbox("me")
    with pytest.raises(SearchError) as error:
        store.search("me", {"limit": 1, "cursor": first["next_cursor"]})
    assert error.value.code == "CURSOR_STALE"


def test_other_mailbox_change_does_not_invalidate_cursor(store):
    store.upsert_message("me", message("a"))
    store.upsert_message("me", message("b"))
    first = store.search("me", {"limit": 1})
    store.upsert_message("other", message("new"))
    assert ids(store.search("me", {"limit": 1, "cursor": first["next_cursor"]})) == ["a"]


def test_cursor_cannot_change_actor_filter_or_page_size_and_cannot_be_tampered(store):
    store.upsert_message("me", message("a"))
    store.upsert_message("me", message("b"))
    cursor = store.search("me", {"limit": 1})["next_cursor"]
    for actor, request in [
        ("other", {"limit": 1, "cursor": cursor}),
        ("me", {"limit": 2, "cursor": cursor}),
        ("me", {"limit": 1, "query": "budget", "cursor": cursor}),
        ("me", {"limit": 1, "folder": "inbox", "cursor": cursor}),
        ("me", {"limit": 1, "cursor": cursor[:-1] + ("A" if cursor[-1] != "A" else "B")}),
    ]:
        with pytest.raises(SearchError) as error:
            store.search(actor, request)
        assert error.value.code == "INVALID_ARGUMENT"


@pytest.mark.parametrize("search_request", [
    None, [], {"actor": "other"}, {"query": 1}, {"query": "a" * 513}, {"folder": None},
    {"folder": []}, {"limit": True}, {"limit": 0}, {"limit": 51}, {"limit": 1.5}, {"limit": float("nan")}, {"limit": float("inf")},
    {"sender": 5}, {"sender": "x" * 321}, {"has_attachment": 1},
    {"cursor": 1}, {"cursor": ""}, {"cursor": "not.a.valid.cursor"},
])
def test_direct_search_rejects_invalid_request(store, search_request):
    with pytest.raises(SearchError) as error:
        store.search("me", search_request)
    assert error.value.code == "INVALID_ARGUMENT"


def test_reset_clears_only_the_actor_and_keeps_revision_monotonic(store):
    store.upsert_message("me", message("m"))
    store.upsert_message("other", message("m"))
    before = store.search("me", {})["mailbox_revision"]
    reset_revision = store.reset("me")
    assert reset_revision > before
    assert store.search("me", {}) == {"items": [], "next_cursor": None, "mailbox_revision": reset_revision}
    assert ids(store.search("other", {"query": "预算"})) == ["m"]
    new_revision = store.upsert_message("me", message("fresh"))
    assert new_revision > reset_revision


def test_failed_write_rolls_back_message_index_and_revision_together(store):
    store.upsert_message("me", message("m", body="oldtoken"))
    before = store.search("me", {"query": "oldtoken"})
    with sqlite3.connect(store.path) as connection:
        connection.execute("""
            CREATE TRIGGER reject_revision BEFORE UPDATE ON mailboxes
            BEGIN SELECT RAISE(ABORT, 'test rejects revision'); END
        """)
    with pytest.raises(sqlite3.IntegrityError):
        store.upsert_message("me", message("m", body="newtoken"))
    assert store.search("me", {"query": "oldtoken"}) == before
    assert ids(store.search("me", {"query": "newtoken"})) == []


def test_search_revision_and_rows_share_a_read_snapshot(store, monkeypatch):
    store.upsert_message("me", message("old"))
    writer = EmailSearchStore(store.path)
    old_revision = store.search("me", {})["mailbox_revision"]
    connect = store._connect
    has_written = False

    def connect_with_interleaved_writer():
        connection = connect()

        def before_select(sql):
            nonlocal has_written
            if sql.startswith("SELECT m.*") and not has_written:
                has_written = True
                writer.upsert_message("me", message("new", received_at_ms=9999))
        connection.set_trace_callback(before_select)
        return connection

    monkeypatch.setattr(store, "_connect", connect_with_interleaved_writer)
    result = store.search("me", {})
    assert has_written
    assert result["mailbox_revision"] == old_revision
    assert ids(result) == ["old"]
    assert ids(store.search("me", {})) == ["new", "old"]


def test_one_store_supports_handlers_on_multiple_threads(store):
    def write(index):
        return store.upsert_message("me", message(f"m{index}", body=f"item-{index}"))
    with ThreadPoolExecutor(max_workers=4) as pool:
        revisions = list(pool.map(write, range(12)))
    assert sorted(revisions) == list(range(1, 13))
    assert len(store.search("me", {})["items"]) == 12


def test_missing_trigram_fails_explicitly(tmp_path, monkeypatch):
    real_connect = EmailSearchStore._connect

    class WithoutFts:
        def __init__(self, connection):
            self.connection = connection

        def execute(self, sql, *args):
            if "USING fts5" in sql:
                raise sqlite3.OperationalError("no such tokenizer: trigram")
            return self.connection.execute(sql, *args)

        def __getattr__(self, name):
            return getattr(self.connection, name)

    monkeypatch.setattr(EmailSearchStore, "_connect", lambda self: WithoutFts(real_connect(self)))
    with pytest.raises(SearchError) as error:
        EmailSearchStore(tmp_path / "unsupported.sqlite")
    assert error.value.code == "FTS5_UNAVAILABLE"


def test_schema_checked_service_uses_the_repository_contract(store):
    pytest.importorskip("jsonschema")
    store.upsert_message("me", message("found"))
    assert ids(execute_search(store, "me", {"query": "项目"})) == ["found"]
    with pytest.raises(SearchError) as error:
        execute_search(store, "me", {"mailbox_id": "other"})
    assert error.value.code == "INVALID_ARGUMENT"


def test_output_contract_detects_invalid_adapter_result(store, tmp_path, monkeypatch):
    pytest.importorskip("jsonschema")
    monkeypatch.setattr(store, "search", lambda *args: {"items": [], "next_cursor": None})
    with pytest.raises(SearchError) as error:
        execute_search(store, "me", {})
    assert error.value.code == "CONTRACT_VIOLATION"


def test_contract_override_is_honored_before_service_execution(store, tmp_path):
    pytest.importorskip("jsonschema")
    domain = json.loads((ROOT / "apps/bundles/email-demo/domain.json").read_text())
    query = next(q for q in domain["queries"] if q["id"] == "email.search_messages.v1")
    query["input_schema"]["properties"]["query"]["maxLength"] = 2
    custom_domain = tmp_path / "domain.json"
    custom_domain.write_text(json.dumps(domain), encoding="utf-8")
    with pytest.raises(SearchError) as error:
        execute_search(store, "me", {"query": "abc"}, custom_domain)
    assert error.value.code == "INVALID_ARGUMENT"


def test_message_validation_precedes_writes(store):
    bad = message("bad", attachments=[{"filename": "data.pdf"}])
    with pytest.raises(SearchError) as error:
        store.upsert_message("me", bad)
    assert error.value.code == "INVALID_ARGUMENT"
    assert store.search("me", {})["mailbox_revision"] == 0



def test_long_unicode_actor_and_message_ids_produce_reusable_cursors(store):
    pytest.importorskip("jsonschema")
    actor = "📧" * 512
    low_id = "📨" * 511 + "a"
    high_id = "📨" * 511 + "b"
    store.upsert_message(actor, message(low_id, thread_id="thread"))
    store.upsert_message(actor, message(high_id, thread_id="thread"))
    first = execute_search(store, actor, {"limit": 1})
    assert 4096 < len(first["next_cursor"]) < 8192
    second = execute_search(store, actor, {"limit": 1, "cursor": first["next_cursor"]})
    assert ids(second) == [low_id]


def test_schema_integral_float_limit_has_same_results_and_cursor_as_integer(store):
    pytest.importorskip("jsonschema")
    store.upsert_message("me", message("a"))
    store.upsert_message("me", message("b"))
    integer_result = execute_search(store, "me", {"limit": 1})
    assert execute_search(store, "me", {"limit": 1.0}) == integer_result
    second = execute_search(store, "me", {"limit": 1.0, "cursor": integer_result["next_cursor"]})
    assert ids(second) == ["a"]
