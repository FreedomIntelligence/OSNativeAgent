"""Persistent, mailbox-scoped email search shared by GUI and tool adapters.

This reference service indexes message metadata and body text, including attachment
filenames. It does not extract attachment contents or deliver mail. The owning
adapter supplies mailbox_id from its authenticated actor or episode context.
"""
from __future__ import annotations

import base64
import binascii
from contextlib import contextmanager
import hashlib
import hmac
import json
import math
from pathlib import Path
import re
import secrets
import sqlite3
import unicodedata
from typing import Any, Iterator

SEARCH_QUERY_ID = "email.search_messages.v1"
DEFAULT_DOMAIN_PATH = Path(__file__).resolve().parents[2] / "apps/bundles/email-demo/domain.json"
_FOLDERS = frozenset(("inbox", "sent", "drafts", "trash"))
_REQUEST_KEYS = frozenset(("query", "folder", "sender", "has_attachment", "limit", "cursor"))
_MESSAGE_KEYS = frozenset((
    "message_id", "thread_id", "folder", "sender", "recipients", "subject", "body",
    "attachments", "received_at_ms",
))


class SearchError(ValueError):
    """Stable service error, suitable for an adapter's error envelope."""

    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code
        self.message = message

    def as_dict(self) -> dict[str, str]:
        return {"code": self.code, "message": self.message}


def _invalid(message: str) -> None:
    raise SearchError("INVALID_ARGUMENT", message)


def _string(value: Any, name: str, *, nonempty: bool = False, maximum: int | None = None) -> str:
    if not isinstance(value, str):
        _invalid(f"{name} must be a string")
    if nonempty and not value:
        _invalid(f"{name} must not be empty")
    if maximum is not None and len(value) > maximum:
        _invalid(f"{name} is longer than {maximum} characters")
    try:
        value.encode("utf-8")
    except UnicodeEncodeError:
        _invalid(f"{name} contains an invalid Unicode surrogate")
    return value


def _normalized(value: str) -> str:
    return unicodedata.normalize("NFKC", value).casefold()


def _json_bytes(value: Any) -> bytes:
    return json.dumps(value, sort_keys=True, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


def _b64encode(value: bytes) -> str:
    return base64.urlsafe_b64encode(value).decode("ascii").rstrip("=")


def _b64decode(value: str) -> bytes:
    if not re.fullmatch(r"[A-Za-z0-9_-]+", value):
        _invalid("cursor is malformed")
    try:
        decoded = base64.b64decode(value + "=" * (-len(value) % 4), altchars=b"-_", validate=True)
        if _b64encode(decoded) != value:
            _invalid("cursor encoding is not canonical")
        return decoded
    except (ValueError, binascii.Error):
        _invalid("cursor is malformed")
    raise AssertionError("unreachable")


def _request(request: Any) -> dict[str, Any]:
    if not isinstance(request, dict) or not set(request) <= _REQUEST_KEYS:
        _invalid("search request contains unsupported fields or is not an object")
    query = _string(request.get("query", ""), "query", maximum=512)
    folder = request.get("folder", "all")
    if not isinstance(folder, str) or folder not in _FOLDERS | {"all"}:
        _invalid("folder must be all, inbox, sent, drafts, or trash")
    sender = request.get("sender")
    if sender is not None:
        sender = _normalized(_string(sender, "sender", maximum=320))
    has_attachment = request.get("has_attachment")
    if has_attachment is not None and type(has_attachment) is not bool:
        _invalid("has_attachment must be a boolean or null")
    limit = request.get("limit", 20)
    # JSON Schema integer includes finite integral JSON numbers such as 1.0.
    if isinstance(limit, float) and math.isfinite(limit) and limit.is_integer():
        limit = int(limit)
    if type(limit) is not int or not 1 <= limit <= 50:
        _invalid("limit must be an integer from 1 to 50")
    cursor = request.get("cursor")
    if cursor is not None:
        _string(cursor, "cursor", maximum=8192)
    # AND is commutative; equivalent whitespace, case, and term ordering reuse a cursor.
    terms = sorted(set(_normalized(query).split()))
    return {
        "terms": terms, "folder": folder, "sender": sender,
        "has_attachment": has_attachment, "limit": limit, "cursor": cursor,
    }


def _message(message: Any) -> dict[str, Any]:
    if not isinstance(message, dict) or set(message) != _MESSAGE_KEYS:
        _invalid("message must contain exactly the documented message fields")
    for name in ("message_id", "thread_id"):
        _string(message[name], name, nonempty=True, maximum=512)
    for name in ("sender", "subject", "body"):
        _string(message[name], name)
    if not isinstance(message["folder"], str) or message["folder"] not in _FOLDERS:
        _invalid("message folder must be inbox, sent, drafts, or trash")
    recipients = message["recipients"]
    if not isinstance(recipients, list):
        _invalid("recipients must be an array of strings")
    for recipient in recipients:
        _string(recipient, "recipient")
    attachments = message["attachments"]
    if not isinstance(attachments, list):
        _invalid("attachments must be an array")
    for attachment in attachments:
        if not isinstance(attachment, dict) or set(attachment) != {"filename", "mime_type"}:
            _invalid("each attachment must contain filename and mime_type")
        _string(attachment["filename"], "attachment filename", nonempty=True)
        _string(attachment["mime_type"], "attachment mime_type", nonempty=True)
    timestamp = message["received_at_ms"]
    if type(timestamp) is not int or not -(2**63) <= timestamp < 2**63:
        _invalid("received_at_ms must be a signed 64-bit integer")
    return message


class EmailSearchStore:
    """SQLite truth and its trigram index, written atomically in one database.

    Each call uses a new connection. Concurrent HTTP handlers may share this
    object, while one read transaction fixes the revision and all result rows.
    Revisions invalidate cursors when the mailbox changes between pages.
    """

    def __init__(self, path: str | Path):
        if str(path) == ":memory:":
            raise ValueError("EmailSearchStore requires a persistent SQLite path")
        self.path = Path(path).resolve()
        self.path.parent.mkdir(parents=True, exist_ok=True)
        connection = self._connect()
        try:
            connection.execute("PRAGMA journal_mode=WAL")
            connection.execute("BEGIN IMMEDIATE")
            connection.execute(
                "CREATE TABLE IF NOT EXISTS mailboxes "
                "(mailbox_id TEXT PRIMARY KEY, revision INTEGER NOT NULL DEFAULT 0)"
            )
            connection.execute(
                "CREATE TABLE IF NOT EXISTS search_metadata (key TEXT PRIMARY KEY, value BLOB NOT NULL)"
            )
            connection.execute("""
                CREATE TABLE IF NOT EXISTS messages (
                    id INTEGER PRIMARY KEY,
                    mailbox_id TEXT NOT NULL REFERENCES mailboxes(mailbox_id),
                    message_id TEXT NOT NULL, thread_id TEXT NOT NULL,
                    folder TEXT NOT NULL, sender TEXT NOT NULL, sender_key TEXT NOT NULL,
                    recipients_json TEXT NOT NULL, subject TEXT NOT NULL, body TEXT NOT NULL,
                    attachments_json TEXT NOT NULL, received_at_ms INTEGER NOT NULL,
                    has_attachment INTEGER NOT NULL, search_text TEXT NOT NULL,
                    UNIQUE (mailbox_id, message_id)
                )
            """)
            connection.execute(
                "CREATE INDEX IF NOT EXISTS messages_mailbox_order "
                "ON messages(mailbox_id, received_at_ms DESC, message_id DESC)"
            )
            try:
                connection.execute(
                    "CREATE VIRTUAL TABLE IF NOT EXISTS messages_fts "
                    "USING fts5(search_text, tokenize='trigram case_sensitive 1')"
                )
            except sqlite3.OperationalError as error:
                raise SearchError(
                    "FTS5_UNAVAILABLE", "SQLite must support FTS5 with the trigram tokenizer"
                ) from error
            connection.execute(
                "INSERT OR IGNORE INTO search_metadata(key,value) VALUES ('cursor_hmac_key',?)",
                (secrets.token_bytes(32),),
            )
            self._cursor_key = bytes(connection.execute(
                "SELECT value FROM search_metadata WHERE key='cursor_hmac_key'"
            ).fetchone()[0])
            connection.commit()
        except Exception:
            connection.rollback()
            raise
        finally:
            connection.close()

    def _connect(self) -> sqlite3.Connection:
        connection = sqlite3.connect(str(self.path), timeout=10, isolation_level=None)
        connection.row_factory = sqlite3.Row
        connection.execute("PRAGMA foreign_keys=ON")
        connection.execute("PRAGMA busy_timeout=10000")
        return connection

    @contextmanager
    def _transaction(self, *, write: bool = False) -> Iterator[sqlite3.Connection]:
        connection = self._connect()
        try:
            connection.execute("BEGIN IMMEDIATE" if write else "BEGIN")
            yield connection
            connection.commit()
        except Exception:
            connection.rollback()
            raise
        finally:
            connection.close()

    @staticmethod
    def _mailbox(mailbox_id: Any) -> str:
        return _string(mailbox_id, "mailbox_id", nonempty=True, maximum=512)

    @staticmethod
    def _ensure_mailbox(connection: sqlite3.Connection, mailbox_id: str) -> None:
        connection.execute("INSERT OR IGNORE INTO mailboxes(mailbox_id) VALUES (?)", (mailbox_id,))

    @staticmethod
    def _advance(connection: sqlite3.Connection, mailbox_id: str) -> int:
        connection.execute("UPDATE mailboxes SET revision=revision+1 WHERE mailbox_id=?", (mailbox_id,))
        return int(connection.execute(
            "SELECT revision FROM mailboxes WHERE mailbox_id=?", (mailbox_id,)
        ).fetchone()[0])

    def upsert_message(self, mailbox_id: str, message: dict[str, Any]) -> int:
        mailbox_id = self._mailbox(mailbox_id)
        message = _message(message)
        search_text = _normalized("\n".join([
            message["subject"], message["body"], message["sender"],
            *message["recipients"], *[a["filename"] for a in message["attachments"]],
        ]))
        values = (
            mailbox_id, message["message_id"], message["thread_id"], message["folder"],
            message["sender"], _normalized(message["sender"]),
            json.dumps(message["recipients"], ensure_ascii=False),
            message["subject"], message["body"],
            json.dumps(message["attachments"], ensure_ascii=False), message["received_at_ms"],
            int(bool(message["attachments"])), search_text,
        )
        with self._transaction(write=True) as connection:
            self._ensure_mailbox(connection, mailbox_id)
            connection.execute("""
                INSERT INTO messages(
                    mailbox_id,message_id,thread_id,folder,sender,sender_key,recipients_json,
                    subject,body,attachments_json,received_at_ms,has_attachment,search_text
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT(mailbox_id,message_id) DO UPDATE SET
                    thread_id=excluded.thread_id,folder=excluded.folder,
                    sender=excluded.sender,sender_key=excluded.sender_key,
                    recipients_json=excluded.recipients_json,subject=excluded.subject,
                    body=excluded.body,attachments_json=excluded.attachments_json,
                    received_at_ms=excluded.received_at_ms,has_attachment=excluded.has_attachment,
                    search_text=excluded.search_text
            """, values)
            row_id = connection.execute(
                "SELECT id FROM messages WHERE mailbox_id=? AND message_id=?",
                (mailbox_id, message["message_id"]),
            ).fetchone()[0]
            connection.execute("DELETE FROM messages_fts WHERE rowid=?", (row_id,))
            # FTS5 stops at NUL. Replace it only in candidates; exact search_text retains it.
            connection.execute(
                "INSERT INTO messages_fts(rowid,search_text) VALUES (?,?)",
                (row_id, search_text.replace("\x00", " ")),
            )
            return self._advance(connection, mailbox_id)

    def delete_message(self, mailbox_id: str, message_id: str) -> bool:
        mailbox_id = self._mailbox(mailbox_id)
        _string(message_id, "message_id", nonempty=True, maximum=512)
        with self._transaction(write=True) as connection:
            row = connection.execute(
                "SELECT id FROM messages WHERE mailbox_id=? AND message_id=?", (mailbox_id, message_id)
            ).fetchone()
            if row is None:
                return False
            connection.execute("DELETE FROM messages_fts WHERE rowid=?", (row["id"],))
            connection.execute("DELETE FROM messages WHERE id=?", (row["id"],))
            self._advance(connection, mailbox_id)
            return True

    def reset_mailbox(self, mailbox_id: str) -> int:
        mailbox_id = self._mailbox(mailbox_id)
        with self._transaction(write=True) as connection:
            self._ensure_mailbox(connection, mailbox_id)
            connection.execute(
                "DELETE FROM messages_fts WHERE rowid IN "
                "(SELECT id FROM messages WHERE mailbox_id=?)", (mailbox_id,)
            )
            connection.execute("DELETE FROM messages WHERE mailbox_id=?", (mailbox_id,))
            return self._advance(connection, mailbox_id)

    reset = reset_mailbox

    def _encode_cursor(self, mailbox_id: str, fingerprint: str, revision: int, row: sqlite3.Row) -> str:
        payload = _json_bytes({
            "v": 1, "m": mailbox_id, "q": fingerprint, "r": revision,
            "t": row["received_at_ms"], "i": row["message_id"],
        })
        return _b64encode(payload) + "." + _b64encode(hmac.digest(self._cursor_key, payload, "sha256"))

    def _decode_cursor(self, token: str, mailbox_id: str, fingerprint: str) -> dict[str, Any]:
        pieces = token.split(".")
        if len(pieces) != 2:
            _invalid("cursor is malformed")
        payload, signature = map(_b64decode, pieces)
        if not hmac.compare_digest(hmac.digest(self._cursor_key, payload, "sha256"), signature):
            _invalid("cursor signature is invalid")
        try:
            value = json.loads(payload)
        except (ValueError, UnicodeDecodeError):
            _invalid("cursor is malformed")
        if not isinstance(value, dict) or set(value) != {"v", "m", "q", "r", "t", "i"}:
            _invalid("cursor is malformed")
        if (type(value["v"]) is not int or value["v"] != 1
                or type(value["r"]) is not int or value["r"] < 0
                or type(value["t"]) is not int or not -(2**63) <= value["t"] < 2**63
                or not isinstance(value["i"], str) or not value["i"]):
            _invalid("cursor is malformed")
        if value["m"] != mailbox_id or value["q"] != fingerprint:
            _invalid("cursor does not belong to this mailbox and search request")
        return value

    def search(self, mailbox_id: str, request: dict[str, Any]) -> dict[str, Any]:
        mailbox_id = self._mailbox(mailbox_id)
        normalized = _request(request)
        fingerprint = hashlib.sha256(_json_bytes({
            key: value for key, value in normalized.items() if key != "cursor"
        })).hexdigest()
        cursor = (self._decode_cursor(normalized["cursor"], mailbox_id, fingerprint)
                  if normalized["cursor"] is not None else None)
        where = ["m.mailbox_id=?"]
        parameters: list[Any] = [mailbox_id]
        if normalized["folder"] == "all":
            where.append("m.folder <> 'trash'")
        else:
            where.append("m.folder=?")
            parameters.append(normalized["folder"])
        if normalized["sender"] is not None:
            where.append("m.sender_key=?")
            parameters.append(normalized["sender"])
        if normalized["has_attachment"] is not None:
            where.append("m.has_attachment=?")
            parameters.append(int(normalized["has_attachment"]))
        terms = normalized["terms"]
        long_terms = [term for term in terms if len(term) >= 3 and "\x00" not in term]
        if long_terms:
            where.append(
                "m.id IN (SELECT rowid FROM messages_fts WHERE messages_fts MATCH ?)"
            )
            parameters.append(" AND ".join('"' + term.replace('"', '""') + '"' for term in long_terms))
        for term in terms:
            where.append("instr(m.search_text,?) > 0")
            parameters.append(term)
        if cursor is not None:
            where.append("(m.received_at_ms < ? OR (m.received_at_ms=? AND m.message_id < ?))")
            parameters.extend((cursor["t"], cursor["t"], cursor["i"]))
        parameters.append(normalized["limit"] + 1)
        with self._transaction() as connection:
            # The first read establishes the WAL snapshot used by the result SELECT.
            row = connection.execute(
                "SELECT revision FROM mailboxes WHERE mailbox_id=?", (mailbox_id,)
            ).fetchone()
            revision = int(row["revision"]) if row is not None else 0
            if cursor is not None and cursor["r"] != revision:
                raise SearchError("CURSOR_STALE", "mailbox changed; restart search without a cursor")
            rows = connection.execute(
                "SELECT m.* FROM messages AS m WHERE " + " AND ".join(where) +
                " ORDER BY m.received_at_ms DESC,m.message_id DESC LIMIT ?", parameters,
            ).fetchall()
            page = rows[:normalized["limit"]]
            next_cursor = (
                self._encode_cursor(mailbox_id, fingerprint, revision, page[-1])
                if len(rows) > normalized["limit"] else None
            )
            items = [{
                "message_id": item["message_id"], "thread_id": item["thread_id"],
                "folder": item["folder"], "sender": item["sender"], "subject": item["subject"],
                "snippet": " ".join(item["body"].split())[:160],
                "received_at_ms": item["received_at_ms"], "has_attachment": bool(item["has_attachment"]),
            } for item in page]
        return {"items": items, "next_cursor": next_cursor, "mailbox_revision": revision}


def execute_search(
    store: EmailSearchStore, mailbox_id: str, request: dict[str, Any],
    domain_path: str | Path | None = None,
) -> dict[str, Any]:
    """Validate the canonical query's request and result around the same service."""
    try:
        from jsonschema import Draft202012Validator
        from jsonschema.exceptions import SchemaError
    except ImportError as error:
        raise SearchError(
            "SCHEMA_VALIDATOR_UNAVAILABLE", "Install osnativeworld[app-bundles] to validate the contract"
        ) from error
    path = Path(domain_path) if domain_path is not None else DEFAULT_DOMAIN_PATH
    try:
        domain = json.loads(path.read_text(encoding="utf-8"))
        matches = [query for query in domain["queries"] if query["id"] == SEARCH_QUERY_ID]
        if len(matches) != 1:
            raise ValueError("the domain must define exactly one canonical search query")
        query = matches[0]
        input_schema, output_schema = query["input_schema"], query["output_schema"]
        Draft202012Validator.check_schema(input_schema)
        Draft202012Validator.check_schema(output_schema)
    except (OSError, ValueError, KeyError, TypeError, SchemaError) as error:
        raise SearchError("CONTRACT_UNAVAILABLE", f"Cannot load search contract: {error}") from error
    input_errors = list(Draft202012Validator(input_schema).iter_errors(request))
    if input_errors:
        raise SearchError("INVALID_ARGUMENT", input_errors[0].message)
    result = store.search(mailbox_id, request)
    output_errors = list(Draft202012Validator(output_schema).iter_errors(result))
    if output_errors:
        raise SearchError("CONTRACT_VIOLATION", output_errors[0].message)
    return result

