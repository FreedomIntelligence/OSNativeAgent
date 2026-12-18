from __future__ import annotations

import copy
import json
import math
import os
import re
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Callable, Mapping, Sequence
from urllib import error, parse, request
from uuid import uuid4

from ..model_config import read_dotenv


_SESSION_ID_PATTERN = re.compile(r"^osa_[A-Za-z0-9-]{8,120}$")
_MAX_EVENT_SEQ = (1 << 53) - 1
_MAX_EVENTS_WAIT_MS = 30_000
_QUERY_RETRY_DELAYS_S = (0.5, 1.0, 2.0, 4.0)
CLIENT_ANSWERS_PROTOCOL = 'osnativeworld.client_answers.v1'
NATIVE_RECEIVER_PROTOCOL = 'osnativeworld.native_client_receiver.v1'
CLIENT_ANSWERS_V2_PROTOCOL = 'osnativeworld.client_answers.v2'
NATIVE_RECEIVER_V2_PROTOCOL = 'osnativeworld.native_client_receiver.v2'
CLIENT_DELIVERIES_PROTOCOL = 'osnativeworld.client_deliveries.v1'
NATIVE_DELIVERY_RECEIVER_PROTOCOL = 'osnativeworld.native_delivery_receiver.v1'
_DIRECT_LOCAL_OPENER = request.build_opener(request.ProxyHandler({}))


def _project_root() -> Path:
    return Path(__file__).resolve().parents[3]


def resolve_runtime_state_root(configured: str | Path) -> Path:
    """Resolve state paths against the runtime directory, independent of cwd."""
    runtime = _project_root() / "runtime"
    path = Path(configured)
    return path.resolve() if path.is_absolute() else (runtime / path).resolve()


def default_runtime_state_root() -> Path:
    configured = os.environ.get("DSH_HOME")
    if configured is None:
        configured = read_dotenv(_project_root() / ".env").get("DSH_HOME")
    return resolve_runtime_state_root(configured if configured and configured.strip() else ".state")


def default_agent_client_token_path() -> Path:
    return default_runtime_state_root() / "agent-client.token"


def default_runtime_runs_root() -> Path:
    value = os.environ.get('OSA_TRAJECTORY_ROOT')
    return Path(value).resolve() if value else default_runtime_state_root() / "runs"


def _json_object(value: Any, *, label: str) -> Mapping[str, Any]:
    if not isinstance(value, Mapping):
        raise OsnativeLiveError(f"{label} must be a JSON object")
    return value


def _read_jsonl(path: Path) -> list[Mapping[str, Any]]:
    if not path.exists():
        return []
    rows: list[Mapping[str, Any]] = []
    for line_number, line in enumerate(
        path.read_text(encoding="utf-8").splitlines(), start=1
    ):
        if not line.strip():
            continue
        try:
            rows.append(_json_object(json.loads(line), label=f"{path.name}:{line_number}"))
        except json.JSONDecodeError as exc:
            raise OsnativeLiveError(
                f"invalid JSONL in {path.name} at line {line_number}: {exc}"
            ) from exc
    return rows


def _read_json(path: Path) -> Mapping[str, Any] | None:
    if not path.exists():
        return None
    try:
        return _json_object(json.loads(path.read_text(encoding="utf-8")), label=path.name)
    except json.JSONDecodeError as exc:
        raise OsnativeLiveError(f"invalid JSON in {path.name}: {exc}") from exc


def _assistant_text(event: Mapping[str, Any]) -> str:
    data = event.get("data")
    if not isinstance(data, Mapping):
        return ""
    message = data.get("message")
    if not isinstance(message, Mapping):
        return ""
    content = message.get("content")
    if not isinstance(content, Sequence) or isinstance(content, (str, bytes)):
        return ""
    texts: list[str] = []
    for item in content:
        if not isinstance(item, Mapping):
            continue
        if item.get("type") != "text":
            continue
        text = item.get("text")
        if isinstance(text, str) and text:
            texts.append(text)
    return "\n".join(texts).strip()


def _validate_session_id(value: Any) -> str:
    if not isinstance(value, str) or _SESSION_ID_PATTERN.fullmatch(value) is None:
        raise OsnativeLiveError(
            "session_id must match osa_[A-Za-z0-9-]{8,120}"
        )
    return value


def _validate_event_seq(value: Any, *, label: str) -> int:
    if (
        isinstance(value, bool)
        or not isinstance(value, int)
        or value < 0
        or value > _MAX_EVENT_SEQ
    ):
        raise OsnativeLiveError(
            f"{label} must be an integer between 0 and {_MAX_EVENT_SEQ}"
        )
    return value


def _validate_wait_ms(value: Any) -> int:
    if (
        isinstance(value, bool)
        or not isinstance(value, int)
        or value < 0
        or value > _MAX_EVENTS_WAIT_MS
    ):
        raise OsnativeLiveError("wait_ms must be an integer between 0 and 30000")
    return value


def _validate_timeout_s(value: Any) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise OsnativeLiveError("timeout_s must be a finite non-negative number")
    timeout = float(value)
    if not math.isfinite(timeout) or timeout < 0:
        raise OsnativeLiveError("timeout_s must be a finite non-negative number")
    return timeout


class OsnativeLiveError(RuntimeError):
    """Raised when the live OS-native runtime cannot be contacted or parsed."""


class AgentTurnTimeout(OsnativeLiveError):
    """The subject did not reach a terminal turn within its execution budget."""


class AgentQueryError(OsnativeLiveError):
    """An unconfirmed submission must not be replayed; retain prior attempts."""

    def __init__(self, message: str, attempts: Sequence[Mapping[str, Any]]) -> None:
        super().__init__(message)
        self.submission_attempts = tuple(attempts)


@dataclass(frozen=True)
class AgentClientResponse:
    status_code: int
    body: Mapping[str, Any]
    submission_attempts: tuple[Mapping[str, Any], ...] = ()


def query_submission_record(response: AgentClientResponse) -> dict[str, Any]:
    """Keep delivery and routing receipts, never credentials or user text."""

    not_delivered = response.body.get("accepted") is False and (
        response.body.get("delivery_status") == "not_delivered"
        or ("delivery_status" not in response.body
            and response.body.get("error") == "SESSION_ROUTING_UNAVAILABLE")
    )
    return {
        "status_code": response.status_code,
        **{key: response.body[key] for key in (
            "query_id", "session_id", "accepted", "delivery_status", "retryable",
            "error", "routing_error", "continuity_route", "routing",
        ) if key in response.body},
        "route": response.body.get(
            "continuity_route", "not_delivered" if not_delivered else "runtime_unspecified",
        ),
    }


@dataclass(frozen=True)
class SessionEventsTerminal:
    """Evaluator-only terminal observation; its events are never Agent input."""

    session_id: str
    before_event_seq: int
    event_seq: int
    state: str
    terminal_reason: str | None
    events: tuple[Mapping[str, Any], ...]


@dataclass(frozen=True)
class TrajectoryMarker:
    session_id: str
    event_seq: int
    model_lines: int
    tool_lines: int
    event_lines: int
    activation_lines: int = 0


@dataclass(frozen=True)
class AssistantTurnMessage:
    event_seq: int
    turn: int | None
    step: int | None
    text: str
    raw: Mapping[str, Any]


@dataclass(frozen=True)
class ToolEvent:
    event_seq: int
    event_type: str
    name: str | None
    turn: int | None
    step: int | None
    raw: Mapping[str, Any]


@dataclass(frozen=True)
class SessionTurnDelta:
    session_id: str
    before: TrajectoryMarker
    after: TrajectoryMarker
    assistant_messages: tuple[AssistantTurnMessage, ...]
    tool_calls: tuple[ToolEvent, ...]
    tool_results: tuple[ToolEvent, ...]
    android_events: tuple[Mapping[str, Any], ...]
    metrics: Mapping[str, Any] | None
    turn_end: Mapping[str, Any]


class AgentClient:
    def __init__(
        self,
        *,
        base_url: str | None = None,
        token_path: str | Path | None = None,
        token: str | None = None,
        timeout_s: float = 30.0,
        opener: Callable[[request.Request, float], Any] | None = None,
    ) -> None:
        from osnativeworld.runtime_endpoints import client_url
        self._base_url = (base_url or client_url()).rstrip("/")
        self._token_path = Path(token_path or default_agent_client_token_path())
        self._timeout_s = max(0.1, float(timeout_s))
        self._opener = opener or self._default_open
        self._token = token if token is not None else self._load_token(self._token_path)
        if len(self._token) < 16 or any(ch in self._token for ch in "\r\n"):
            raise OsnativeLiveError("malformed Agent Client token")

    @staticmethod
    def _load_token(path: Path) -> str:
        try:
            token = path.read_text(encoding="utf-8").strip()
        except OSError as exc:
            raise OsnativeLiveError(f"cannot read Agent Client token from {path}") from exc
        if len(token) < 16 or any(ch in token for ch in "\r\n"):
            raise OsnativeLiveError(f"malformed Agent Client token file at {path}")
        return token

    @staticmethod
    def _default_open(req: request.Request, timeout: float) -> Any:
        # The Agent Client is a loopback-only control surface.  Never let
        # urllib route it through a developer-machine HTTP(S) proxy: wildcard
        # NO_PROXY entries (for example ``127.*``) are not interpreted
        # consistently across Python/platform combinations and can turn a
        # local read into a proxy 502 or a long cleanup stall.
        return _DIRECT_LOCAL_OPENER.open(req, timeout=timeout)

    def _request(
        self,
        method: str,
        path: str,
        payload: Mapping[str, Any] | None = None,
        *,
        timeout_s: float | None = None,
    ) -> AgentClientResponse:
        data = None
        headers = {
            "Authorization": f"Bearer {self._token}",
            "Accept": "application/json",
        }
        if payload is not None:
            data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json; charset=utf-8"
        req = request.Request(
            f"{self._base_url}{path}",
            data=data,
            headers=headers,
            method=method,
        )
        effective_timeout = self._timeout_s if timeout_s is None else max(0.1, timeout_s)
        attempts = 3 if method == "GET" else 1
        for attempt in range(attempts):
            try:
                response = self._opener(req, effective_timeout)
                status_code = int(getattr(response, "status", 200))
                raw = response.read()
                break
            except error.HTTPError as exc:
                status_code = int(exc.code)
                raw = exc.read()
                break
            except OSError as exc:
                if attempt + 1 >= attempts:
                    raise OsnativeLiveError(
                        f"Agent Client request failed: {type(exc).__name__}"
                    ) from exc
                # Only idempotent reads retry, over a short local-transport
                # window. Query/control POSTs are never replayed here.
                time.sleep((0.10, 0.25)[attempt])

        try:
            body = _json_object(json.loads(raw.decode("utf-8")), label="Agent Client response")
        except (UnicodeDecodeError, json.JSONDecodeError) as exc:
            raise OsnativeLiveError("Agent Client returned invalid JSON") from exc
        return AgentClientResponse(status_code=status_code, body=body)

    def status(self) -> AgentClientResponse:
        return self._request("GET", "/v1/status")

    def sessions(self) -> AgentClientResponse:
        """Read runtime-owned Session ids for observation, never route selection."""

        return self._request("GET", "/v1/sessions")

    def trajectory(self, session_id: str) -> AgentClientResponse:
        return self._request("GET", f"/v1/trajectories/{_validate_session_id(session_id)}")

    def control(self, operation: str) -> AgentClientResponse:
        # Clear waits for active agents and pending recap requests before
        # archiving memory. Do not acknowledge/retry it as a 30 s state toggle.
        return self._request(
            "POST", "/v1/control", {"operation": operation},
            timeout_s=max(self._timeout_s, 240.0) if operation == "clear" else None,
        )

    def query(self, text: str, *, session_id: str | None = None) -> AgentClientResponse:
        payload: dict[str, Any] = {"text": text}
        if session_id:
            payload["session_id"] = session_id
        # A plain Query may include one bounded auxiliary Session-route call
        # before Android acknowledges the queue. Keep this HTTP envelope wider
        # than the runtime's 10 s gate + 60 s route + 30 s Android bounds; the
        # subsequent Agent turn has its own independently enforced timeout.
        attempts: list[Mapping[str, Any]] = []
        for attempt in range(len(_QUERY_RETRY_DELAYS_S) + 1):
            started = time.monotonic()
            try:
                response = self._request(
                    "POST", "/v1/query", payload, timeout_s=max(self._timeout_s, 105.0)
                )
            except OsnativeLiveError as exc:
                attempts.append({
                    "attempt": attempt + 1, "accepted": None,
                    "delivery_status": "unknown", "error": type(exc).__name__,
                    "elapsed_ms": round((time.monotonic() - started) * 1000),
                })
                raise AgentQueryError(str(exc), attempts) from exc
            receipt = query_submission_record(response)
            receipt.update(attempt=attempt + 1,
                           elapsed_ms=round((time.monotonic() - started) * 1000))
            attempts.append(receipt)
            # This specific runtime error is issued before Android enqueue.
            # Generic 5xx, malformed responses and transport failures do not
            # establish non-delivery and must never replay a user operation.
            retry = (
                response.status_code == 503
                and response.body.get("accepted") is False
                and response.body.get("retryable") is True
                and response.body.get("error") == "SESSION_ROUTING_UNAVAILABLE"
                and response.body.get("delivery_status", "not_delivered") == "not_delivered"
            )
            if not retry or attempt == len(_QUERY_RETRY_DELAYS_S):
                return AgentClientResponse(response.status_code, response.body, tuple(attempts))
            delay = _QUERY_RETRY_DELAYS_S[attempt]
            receipt["retry_delay_s"] = delay
            time.sleep(delay)
        raise AssertionError("query retry loop exhausted without a response")

    def session_events(
        self,
        session_id: str,
        *,
        after: int = 0,
        wait_ms: int = 0,
    ) -> AgentClientResponse:
        valid_session_id = _validate_session_id(session_id)
        valid_after = _validate_event_seq(after, label="after")
        valid_wait_ms = _validate_wait_ms(wait_ms)
        query = parse.urlencode({"after": valid_after, "wait_ms": valid_wait_ms})
        return self._request(
            "GET",
            f"/v1/sessions/{valid_session_id}/events?{query}",
            timeout_s=max(self._timeout_s, valid_wait_ms / 1_000 + 2.0),
        )

    def session_answers(self, session_id: str, *, after: int = 0) -> AgentClientResponse:
        """Read public conversation output as an ordinary API user."""
        session_id = _validate_session_id(session_id)
        after = _validate_event_seq(after, label='after')
        return self._request('GET', f'/v1/sessions/{session_id}/answers?after={after}')

    def deliveries(self, *, after: int = 0) -> AgentClientResponse:
        """Read the independent stream of actual Android notification receipts."""
        after = _validate_event_seq(after, label='after')
        return self._request('GET', '/v1/deliveries?' + parse.urlencode({'after': after}))


class _NativeReceiver:
    """Common receipt bookkeeping. A gap never disables other streams."""

    def __init__(self, client, *, phone_clock, trace_path=None):
        self._client, self._phone_clock = client, phone_clock
        self._path = Path(trace_path) if trace_path is not None else None
        self._messages: list[dict[str, Any]] = []
        self._gaps: list[dict[str, Any]] = []
        self._gap_history: list[dict[str, Any]] = []
        self._stream_id: str | None = None
        self._api_protocol: str | None = None
        self._ready = False
        self._trace_initialized = False
        self._last_clock_ms: int | None = None
        self._gap_counter = 0
        self._conflicting_delivery_ids: set[str] = set()

    def _add_gap(self, reason, *, session_id=None, after=None, recoverable=False,
                 affects_capture=True, **detail):
        scope = (reason, session_id, after, self._stream_id, affects_capture)
        for gap in self._gaps:
            if (gap['reason'], gap.get('session_id'), gap.get('after'),
                    gap.get('stream_id'), gap['affects_capture']) == scope:
                gap['occurrences'] += 1
                return
        self._gap_counter += 1
        self._gaps.append({'gap_id': self._gap_counter, 'reason': reason,
            'channel': self._channel, 'stream_id': self._stream_id,
            **({'session_id': session_id} if session_id else {}),
            **({'after': after} if after is not None else {}),
            'recoverable': recoverable, 'affects_capture': affects_capture,
            'occurrences': 1, **detail})

    def _record(self, value):
        if self._path is None:
            return
        try:
            if not self._trace_initialized:
                self._path.parent.mkdir(parents=True, exist_ok=True)
                self._path.touch(exist_ok=False)
                self._trace_initialized = True
            with self._path.open('a', encoding='utf-8') as stream:
                stream.write(json.dumps(value, ensure_ascii=False) + '\n')
                stream.flush()
                os.fsync(stream.fileno())
        except OSError as error:
            # The authoritative report snapshot retains every actual receipt.
            # A secondary JSONL failure is not permission to stop observing or
            # to replay an already received event at a fabricated later time.
            self._add_gap('receiver_archive_write_failed', session_id=value.get('session_id'),
                          affects_capture=False, error_type=type(error).__name__,
                          record_type=value.get('event_type'))

    def _fail(self, reason, *, session_id=None, after=None, recoverable=False, **detail):
        self._add_gap(reason, session_id=session_id, after=after,
                      recoverable=recoverable, **detail)
        self._record({'event_type': 'receiver_fault', 'reason': reason,
                      **({'session_id': session_id} if session_id else {})})
        raise OsnativeLiveError('native receiver evidence failure: ' + reason)

    def _read_clock(self, *, session_id=None, after=None, track=True):
        try:
            at = self._phone_clock()
        except Exception:
            self._fail('phone_clock_unavailable', session_id=session_id, after=after, recoverable=True)
        if type(at) is not int or at < 0:
            self._fail('phone_clock_unavailable', session_id=session_id, after=after, recoverable=True)
        if track:
            if self._last_clock_ms is not None and at < self._last_clock_ms:
                self._fail('phone_clock_regressed', session_id=session_id, after=after)
            self._last_clock_ms = at
        return at

    def _recover_transport(self, *, session_id, after, newest, lower, upper):
        remaining = []
        for gap in self._gaps:
            if (gap['recoverable'] and gap.get('session_id') == session_id
                    and gap.get('after') == after and gap.get('stream_id') == self._stream_id):
                self._gap_history.append({**gap, 'resolved': True, 'verified_through_event_seq': newest,
                                          'recovered_after_ms': lower, 'recovered_by_ms': upper})
            else:
                remaining.append(gap)
        self._gaps = remaining

    @property
    def active(self):
        # Unresolved coverage is exposed in snapshots; normal bounded polling
        # can still collect another Session or recover a transient read failure.
        return self._ready

    def _capture_complete(self):
        return (self._ready and not getattr(self, '_preclear_pending', False)
                and not any(gap['affects_capture'] for gap in self._gaps))

    def _archive_complete(self):
        return not any(not gap['affects_capture'] for gap in self._gaps)

    def _payload(self, response, *, session_id, after, records_key, record_coverage=True):
        if response.status_code != 200:
            self._fail('public_' + records_key + '_http_' + str(response.status_code),
                       session_id=session_id, after=after, recoverable=response.status_code != 409)
        body = response.body
        if not isinstance(body, Mapping):
            self._fail('invalid_public_' + records_key, session_id=session_id, after=after)
        if body.get('stream_id') != self._stream_id:
            self._fail('public_' + records_key + '_stream_changed', session_id=session_id, after=after)
        if (body.get('protocol') != self._api_protocol
                or (session_id is not None and body.get('session_id') != session_id)
                or type(body.get('after')) is not int or body['after'] != after
                or type(body.get('complete')) is not bool or type(body.get('truncated')) is not bool
                or not isinstance(body.get(records_key), list)):
            self._fail('incomplete_or_invalid_public_' + records_key, session_id=session_id, after=after)
        if (self._api_protocol != CLIENT_ANSWERS_PROTOCOL and 'earliest_event_seq' not in body
                or 'gaps' in body and (not isinstance(body['gaps'], list)
                                      or any(not isinstance(gap, Mapping) for gap in body['gaps']))):
            self._fail('invalid_public_' + records_key + '_coverage', session_id=session_id, after=after)
        if records_key == 'answers' and 'conflicting_source_event_seqs' in body:
            conflicts = body['conflicting_source_event_seqs']
            if (not isinstance(conflicts, list) or any(type(seq) is not int
                    or not 0 <= seq <= _MAX_EVENT_SEQ for seq in conflicts)):
                self._fail('invalid_public_answer_conflict_identities', session_id=session_id, after=after)
            if conflicts:
                self._add_gap('producer_conflicting_public_answer_source_identity',
                              session_id=session_id, after=after, source_event_seqs=list(conflicts))
        try:
            newest = _validate_event_seq(body.get('event_seq'), label=records_key + ' cursor')
        except OsnativeLiveError:
            self._fail('invalid_public_' + records_key + '_cursor', session_id=session_id, after=after)
        if newest < after:
            self._fail('regressed_public_' + records_key + '_cursor', session_id=session_id, after=after)
        earliest = body.get('earliest_event_seq')
        if earliest is not None and (type(earliest) is not int or not 1 <= earliest <= newest):
            self._fail('invalid_public_' + records_key + '_earliest_cursor', session_id=session_id, after=after)
        if record_coverage and body['truncated']:
            self._add_gap('truncated_public_' + records_key, session_id=session_id, after=after,
                          earliest_event_seq=earliest)
        if record_coverage and (not body['complete'] or body.get('gaps')):
            self._add_gap('producer_incomplete_public_' + records_key, session_id=session_id,
                          after=after, producer_gaps=copy.deepcopy(body.get('gaps', [])))
        first = max(after + 1, earliest) if body['truncated'] and earliest is not None else after + 1
        return body, newest, first


class NativeUserReceiver(_NativeReceiver):
    """An actual API user; public content and phone receipt time, never model logs."""

    _channel = 'native_client_api'

    def __init__(self, client: AgentClient, *, phone_clock: Callable[[], int],
                 trace_path: str | Path | None = None, allow_legacy: bool = True):
        super().__init__(client, phone_clock=phone_clock, trace_path=trace_path)
        self._allow_legacy = allow_legacy
        self._cursors: dict[str, int] = {}
        self._source_events: dict[tuple[str, int], dict[str, Any]] = {}
        self._initial_clear_bound = False

    @staticmethod
    def supported(status: Mapping[str, Any]) -> bool:
        runtime = status.get('runtime')
        return (isinstance(runtime, Mapping)
                and runtime.get('user_answer_api') in {CLIENT_ANSWERS_PROTOCOL, CLIENT_ANSWERS_V2_PROTOCOL}
                and isinstance(runtime.get('user_answer_stream_id'), str)
                and bool(runtime['user_answer_stream_id'].strip()))

    @property
    def modern(self):
        return self._api_protocol == CLIENT_ANSWERS_V2_PROTOCOL

    def receive_optional(self, session_id: str) -> None:
        if self.active:
            try:
                self.receive(session_id)
            except OsnativeLiveError:
                pass  # Retained per-session gap; other Sessions still receive.

    def drain_optional(self, session_ids: Sequence[str]) -> None:
        for session_id in session_ids:
            self.receive_optional(session_id)

    def preflight(self, status: Mapping[str, Any]) -> None:
        runtime = status.get('runtime')
        allowed = {CLIENT_ANSWERS_V2_PROTOCOL} | ({CLIENT_ANSWERS_PROTOCOL} if self._allow_legacy else set())
        if not isinstance(runtime, Mapping) or runtime.get('user_answer_api') not in allowed:
            self._fail('public_answers_api_unavailable_before_model_request')
        if not callable(getattr(self._client, 'session_answers', None)):
            self._fail('public_answers_client_unavailable')
        stream_id = runtime.get('user_answer_stream_id')
        if not isinstance(stream_id, str) or not stream_id.strip():
            self._fail('public_answers_stream_identity_unavailable')
        self._stream_id, self._api_protocol = stream_id, runtime['user_answer_api']
        # The pre-RESET probe proves clock availability, not a cross-run epoch.
        self._read_clock(track=False)
        try:
            probe = self._client.session_answers('osa_receiver-probe-' + uuid4().hex, after=0)
        except Exception as error:
            self._fail('public_answers_probe_failed_before_model_request:' + type(error).__name__)
        if (probe.status_code != 404 or probe.body.get('error') != 'SESSION_NOT_FOUND'
                or probe.body.get('protocol') != self._api_protocol
                or probe.body.get('stream_id') != self._stream_id):
            self._fail('public_answers_probe_invalid_before_model_request')
        self._ready = True
        self._record({'event_type': 'receiver_ready', 'protocol': self.snapshot()['protocol'],
                      'receiver': 'benchmark_client_api', 'stream_id': self._stream_id})

    def bind_after_clear(self, clear_receipt: Mapping[str, Any]) -> None:
        stream_id = clear_receipt.get('user_answer_stream_id')
        if (not self._ready or self._initial_clear_bound or not self._capture_complete() or self._messages or self._cursors
                or clear_receipt.get('ok') is not True
                or clear_receipt.get('user_answer_api') != self._api_protocol
                or not isinstance(stream_id, str) or not stream_id.strip() or stream_id == self._stream_id):
            self._fail('public_answers_initial_clear_epoch_invalid')
        self._stream_id, self._last_clock_ms = stream_id, None
        self._initial_clear_bound = True
        self._record({'event_type': 'receiver_bound_after_clear', 'stream_id': stream_id})

    @staticmethod
    def _typed_public(row):
        activation = row.get('activation')
        return ({'visibility', 'message_kind', 'turn', 'activation'} <= row.keys()
            and row.get('visibility') == 'public'
            and isinstance(row.get('message_kind'), str) and row['message_kind'] in {'progress', 'final', 'unknown'}
            and (row.get('turn') is None or type(row.get('turn')) is int and row['turn'] >= 0)
            and isinstance(activation, Mapping) and {'kind', 'query_id', 'event_id'} <= activation.keys()
            and isinstance(activation.get('kind'), str) and activation['kind'] in {'query', 'event', 'unknown'}
            and all(activation.get(key) is None or isinstance(activation.get(key), str)
                    and bool(activation[key].strip()) for key in ('query_id', 'event_id')))

    def receive(self, session_id: str) -> None:
        session_id = _validate_session_id(session_id)
        after = self._cursors.get(session_id, 0)
        if not self._ready:
            self._fail('receiver_not_preflighted', session_id=session_id, after=after)
        lower = self._read_clock(session_id=session_id, after=after)
        try:
            response = self._client.session_answers(session_id, after=after)
        except Exception as error:
            self._fail('public_answers_request_failed:' + type(error).__name__,
                       session_id=session_id, after=after, recoverable=True)
        upper = self._read_clock(session_id=session_id, after=after)
        body, newest, first = self._payload(response, session_id=session_id, after=after, records_key='answers')
        previous, collected, new_sources = first - 1, [], {}
        producer_conflicts = set(body.get('conflicting_source_event_seqs', []))
        self._mark_answer_conflicts(session_id, producer_conflicts)

        def invalid(reason):
            # A damaged later record must not discard an already verified
            # prefix or cause it to be received again at a later phone time.
            if new_sources:
                self._mark_answer_conflicts(session_id, producer_conflicts, collected)
                self._store_answers(session_id, previous, lower, upper, collected, new_sources)
            self._fail(reason, session_id=session_id, after=after)

        for row in body['answers']:
            if (not isinstance(row, Mapping) or type(row.get('event_seq')) is not int
                    or row['event_seq'] != previous + 1 or row['event_seq'] > newest
                    or type(row.get('source_event_seq')) is not int
                    or not 0 <= row['source_event_seq'] <= _MAX_EVENT_SEQ
                    or not isinstance(row.get('text'), str) or type(row.get('interrupted')) is not bool
                    or self.modern and not self._typed_public(row)):
                invalid('missing_or_invalid_public_answer_event')
            key = session_id, row['source_event_seq']
            if key in self._source_events or key in new_sources:
                self._mark_answer_conflicts(session_id, {row['source_event_seq']}, collected)
                invalid('conflicting_public_answer_source_identity')
            previous = row['event_seq']
            new_sources[key] = copy.deepcopy(dict(row))
            if not row['text'].strip() or row['text'].strip() == '[os_event_silent_no_delivery]':
                continue
            namespace = self._stream_id + ':' if self.modern else ''
            receipt = {'delivery_id': f'native-client:{namespace}{session_id}:{row["event_seq"]}',
                'delivery_protocol': 'osnativeworld.user_delivery_receipt.v1', 'kind': 'answer',
                'channel': 'native_client_api', 'receiver': 'benchmark_client_api', 'observed': True,
                'text': row['text'], 'received_after_ms': lower, 'received_by_ms': upper,
                'session_id': session_id, 'public_event_seq': row['event_seq'], 'stream_id': self._stream_id,
                'source_event_seq': row['source_event_seq'], 'interrupted': row['interrupted'],
                'source_ref': f'/v1/sessions/{session_id}/answers?after={after}',
                'source': 'native_public_answer_api', 'clock_domain': 'environment',
                'evidence_mode': 'native_public_api' if self.modern else 'legacy_public_archive_compatibility',
                'receipt_scope': 'Public API user received the answer; Android UI display is not asserted.'}
            if self.modern:
                receipt.update(visibility='public', message_kind=row['message_kind'], turn=row.get('turn'),
                               activation=copy.deepcopy(dict(row['activation'])))
            collected.append(receipt)
        if (body['answers'] and previous != newest or not body['answers'] and newest != after):
            invalid('missing_or_regressed_public_answer_cursor')
        self._mark_answer_conflicts(session_id, producer_conflicts, collected)
        self._store_answers(session_id, newest, lower, upper, collected, new_sources)
        if body['complete'] and not body['truncated']:
            self._recover_transport(session_id=session_id, after=after, newest=newest, lower=lower, upper=upper)

    def _mark_answer_conflicts(self, session_id, source_seqs, collected=()):
        for receipt in (*self._messages, *collected):
            if (receipt['session_id'] == session_id and receipt['source_event_seq'] in source_seqs):
                self._conflicting_delivery_ids.add(receipt['delivery_id'])

    def _store_answers(self, session_id, newest, lower, upper, collected, new_sources):
        self._messages.extend(collected)
        self._source_events.update(new_sources)
        self._cursors[session_id] = newest
        for receipt in collected:
            self._record({'event_type': 'delivery', **receipt})
        self._record({'event_type': 'receiver_checkpoint', 'session_id': session_id,
                      'event_seq': newest, 'received_after_ms': lower, 'received_by_ms': upper})

    def drain(self, session_ids: Sequence[str]) -> None:
        for session_id in session_ids:
            self.receive(session_id)

    def snapshot(self) -> dict[str, Any]:
        complete = self._capture_complete()
        sessions = set(self._cursors) | {gap['session_id'] for gap in self._gaps if gap.get('session_id')}
        global_gap = any(gap['affects_capture'] and not gap.get('session_id') for gap in self._gaps)
        session_coverage = {session: {'cursor': self._cursors.get(session, 0),
            'complete': self._ready and not global_gap and not any(
                gap['affects_capture'] and gap.get('session_id') == session for gap in self._gaps)}
            for session in sorted(sessions)}
        return {'protocol': NATIVE_RECEIVER_V2_PROTOCOL if self.modern else NATIVE_RECEIVER_PROTOCOL,
            'api_protocol': self._api_protocol, 'receiver': 'benchmark_client_api',
            'source': 'native_public_answer_api', 'clock_domain': 'environment',
            'evidence_mode': 'native_public_api' if self.modern else 'legacy_public_archive_compatibility',
            'stream_id': self._stream_id, 'complete': complete, 'capture_complete': complete,
            'messages': copy.deepcopy(self._messages), 'gaps': copy.deepcopy(self._gaps),
            'conflicting_delivery_ids': sorted(self._conflicting_delivery_ids),
            'gap_history': copy.deepcopy(self._gap_history), 'archive_complete': self._archive_complete(),
            'session_cursors': dict(self._cursors),
            'coverage': {'initialized': self._ready, 'session_cursors': dict(self._cursors),
                         'initial_clear_bound': self._initial_clear_bound,
                         'sessions': session_coverage,
                         'observed_receipts': len(self._messages), 'transport_complete': complete},
            'scope': 'Actual public API receipts with environment-clock bounds; no model archive or UI inference.'}


class NativeDeliveryReceiver(_NativeReceiver):
    """Collect actual Android posting proofs through an independent public feed."""

    _channel = 'android_notification'

    def __init__(self, client: AgentClient, *, phone_clock: Callable[[], int],
                 trace_path: str | Path | None = None):
        super().__init__(client, phone_clock=phone_clock, trace_path=trace_path)
        self._api_protocol = CLIENT_DELIVERIES_PROTOCOL
        self._cursor = 0
        self._events: list[dict[str, Any]] = []
        self._unconfirmed: list[dict[str, Any]] = []
        self._receipt_ids: dict[str, dict[str, Any]] = {}
        self._preclear_pending = False
        self._initial_clear_bound = False

    @staticmethod
    def supported(status: Mapping[str, Any]) -> bool:
        runtime = status.get('runtime')
        return (isinstance(runtime, Mapping) and runtime.get('user_delivery_api') == CLIENT_DELIVERIES_PROTOCOL
            and isinstance(runtime.get('user_delivery_stream_id'), str)
            and bool(runtime['user_delivery_stream_id'].strip()))

    def preflight(self, status: Mapping[str, Any]) -> None:
        if not self.supported(status) or not callable(getattr(self._client, 'deliveries', None)):
            self._fail('public_deliveries_api_unavailable_before_model_request')
        self._stream_id = status['runtime']['user_delivery_stream_id']
        self._read_clock(track=False)
        try:
            response = self._client.deliveries(after=0)
        except Exception as error:
            self._fail('public_deliveries_probe_failed_before_model_request:' + type(error).__name__)
        # Probe route/schema only. Existing pre-clear output is not this run.
        body, _, _ = self._payload(response, session_id=None, after=0, records_key='events', record_coverage=False)
        self._preclear_pending = bool(body['events'] or not body['complete'] or body['truncated'] or body.get('gaps'))
        self._ready = True
        self._record({'event_type': 'receiver_ready', 'protocol': NATIVE_DELIVERY_RECEIVER_PROTOCOL,
                      'stream_id': self._stream_id})

    def bind_after_clear(self, clear_receipt: Mapping[str, Any]) -> None:
        stream_id = clear_receipt.get('user_delivery_stream_id')
        if (not self._ready or self._initial_clear_bound
                or any(gap['affects_capture'] for gap in self._gaps) or self._events or self._cursor
                or clear_receipt.get('ok') is not True or clear_receipt.get('user_delivery_api') != self._api_protocol
                or not isinstance(stream_id, str) or not stream_id.strip() or stream_id == self._stream_id):
            self._fail('public_deliveries_initial_clear_epoch_invalid')
        self._stream_id, self._last_clock_ms = stream_id, None
        self._preclear_pending, self._initial_clear_bound = False, True
        self._record({'event_type': 'receiver_bound_after_clear', 'stream_id': stream_id})

    def receive_optional(self) -> None:
        if self.active:
            try:
                self.receive()
            except OsnativeLiveError:
                pass

    def drain_optional(self) -> None:
        self.receive_optional()

    def receive(self) -> None:
        after = self._cursor
        if not self._ready:
            self._fail('receiver_not_preflighted', after=after)
        if self._preclear_pending:
            raise OsnativeLiveError('public notification receiver requires initial clear')
        lower = self._read_clock(after=after)
        try:
            response = self._client.deliveries(after=after)
        except Exception as error:
            self._fail('public_deliveries_request_failed:' + type(error).__name__, after=after, recoverable=True)
        upper = self._read_clock(after=after)
        body, newest, first = self._payload(response, session_id=None, after=after, records_key='events')
        previous, events, deliveries, unconfirmed, identifiers = first - 1, [], [], [], {}
        producer_gaps = body.get('gaps', [])
        self._mark_delivery_conflicts(producer_gaps)

        def invalid(reason, **detail):
            if events:
                self._mark_delivery_conflicts(producer_gaps, events)
                self._store_deliveries(events[-1]['public_event_seq'], lower, upper,
                                       events, deliveries, unconfirmed, identifiers)
            self._fail(reason, after=after, **detail)

        for row in body['events']:
            if (not isinstance(row, Mapping) or type(row.get('event_seq')) is not int
                    or row['event_seq'] != previous + 1 or row['event_seq'] > newest):
                invalid('missing_or_invalid_public_delivery_event')
            try:
                session_id = _validate_session_id(row.get('session_id'))
            except OsnativeLiveError:
                invalid('invalid_public_delivery_session')
            if not isinstance(row.get('call_id'), str) or not row['call_id'].strip():
                invalid('invalid_public_delivery_call_identity', session_id=session_id)
            receipt = row.get('receipt')
            if (not isinstance(receipt, Mapping) or receipt.get('protocol') != 'osnativeworld.notification_delivery.v1'
                    or receipt.get('channel') != 'android_notification'
                    or type(receipt.get('submitted')) is not bool or type(receipt.get('observed')) is not bool
                    or receipt.get('observed') and not receipt['submitted']):
                invalid('invalid_android_delivery_receipt', session_id=session_id)
            previous = row['event_seq']
            common = {'session_id': session_id, 'call_id': row['call_id'], 'public_event_seq': previous,
                'stream_id': self._stream_id, 'source_ref': f'/v1/deliveries?after={after}',
                'source': 'native_platform_receipt_api', 'clock_domain': 'environment',
                'captured_after_ms': lower, 'captured_by_ms': upper}
            event = {**copy.deepcopy(dict(row)), **common}
            if receipt['submitted']:
                submitted = receipt.get('submitted_at_ms')
                if type(submitted) is not int or not 0 <= submitted <= upper:
                    invalid('invalid_notification_submission_clock', session_id=session_id)
            if receipt['observed']:
                if (not isinstance(receipt.get('delivery_id'), str) or not receipt['delivery_id'].strip()
                        or not isinstance(receipt.get('text'), str) or not receipt['text'].strip()
                        or type(receipt.get('posted_at_ms')) is not int
                        or not submitted <= receipt['posted_at_ms'] <= upper):
                    invalid('invalid_confirmed_notification_receipt', session_id=session_id)
                identifier = receipt['delivery_id']
                prior = identifiers.get(identifier, self._receipt_ids.get(identifier))
                if prior is not None and prior != dict(receipt):
                    self._conflicting_delivery_ids.add(identifier)
                    invalid('conflicting_notification_delivery_identity', session_id=session_id,
                            delivery_id=identifier)
                identifiers[identifier] = copy.deepcopy(dict(receipt))
                if prior is None:
                    deliveries.append({**copy.deepcopy(dict(receipt)), **common, 'kind': 'notification',
                                       'receiver': 'android_notification_listener'})
            elif receipt['submitted']:
                # No text, ID, or posting timestamp is invented for an attempt
                # whose Android listener confirmation was not observed.
                unconfirmed.append({**copy.deepcopy(dict(receipt)), **common,
                    'kind': 'notification', 'receiver': 'android_notification_listener',
                    'possible_after_ms': receipt['submitted_at_ms'], 'reason': 'notification_delivery_unconfirmed'})
            events.append(event)
        if body['events'] and previous != newest or not body['events'] and newest != after:
            invalid('missing_or_regressed_public_delivery_cursor')
        self._mark_delivery_conflicts(producer_gaps, events)
        self._store_deliveries(newest, lower, upper, events, deliveries, unconfirmed, identifiers)
        if body['complete'] and not body['truncated']:
            self._recover_transport(session_id=None, after=after, newest=newest, lower=lower, upper=upper)

    def _mark_delivery_conflicts(self, producer_gaps, events=()):
        sources = {(gap.get('session_id'), gap.get('call_id')) for gap in producer_gaps
                   if isinstance(gap.get('reason'), str) and gap['reason'].startswith('conflicting_')
                   and isinstance(gap.get('session_id'), str) and isinstance(gap.get('call_id'), str)}
        for event in (*self._events, *events):
            receipt = event['receipt']
            if (receipt.get('observed') is True and (event['session_id'], event['call_id']) in sources):
                self._conflicting_delivery_ids.add(receipt['delivery_id'])

    def _store_deliveries(self, newest, lower, upper, events, deliveries, unconfirmed, identifiers):
        self._events.extend(events)
        self._messages.extend(deliveries)
        self._unconfirmed.extend(unconfirmed)
        self._receipt_ids.update(identifiers)
        self._cursor = newest
        for event in events:
            self._record({'event_type': 'notification_receipt', **event})
        self._record({'event_type': 'receiver_checkpoint', 'event_seq': newest,
                      'captured_after_ms': lower, 'captured_by_ms': upper})

    def snapshot(self) -> dict[str, Any]:
        captured = self._capture_complete()
        return {'protocol': NATIVE_DELIVERY_RECEIVER_PROTOCOL, 'api_protocol': self._api_protocol,
            'receiver': 'android_notification_listener', 'source': 'native_platform_receipt_api',
            'evidence_mode': 'native_platform_receipts', 'clock_domain': 'environment',
            'stream_id': self._stream_id, 'deliveries': copy.deepcopy(self._messages),
            'unconfirmed_messages': copy.deepcopy(self._unconfirmed), 'events': copy.deepcopy(self._events),
            'capture_complete': captured, 'complete': captured and not self._unconfirmed,
            'gaps': copy.deepcopy(self._gaps), 'gap_history': copy.deepcopy(self._gap_history),
            'conflicting_delivery_ids': sorted(self._conflicting_delivery_ids),
            'archive_complete': self._archive_complete(), 'cursor': self._cursor,
            'coverage': {'initialized': self._ready, 'event_cursor': self._cursor,
                         'initial_clear_bound': self._initial_clear_bound,
                         'waiting_for_initial_clear': self._preclear_pending,
                         'observed_receipts': len(self._messages), 'unconfirmed_attempts': len(self._unconfirmed),
                         'transport_complete': captured},
            'scope': 'Actual Android posting proofs; API retrieval times never substitute for posting time.'}


class SessionEventsObserver:
    """Waits on the redacted Client event stream without feeding events to Agent."""

    def __init__(
        self,
        client: AgentClient,
        *,
        clock: Callable[[], float] = time.monotonic,
        health_check: Callable[[], None] | None = None,
        output_receiver: Callable[[str], None] | None = None,
    ) -> None:
        self._client = client
        self._clock = clock
        self._health_check = health_check or (lambda: None)
        self._output_receiver = output_receiver

    def set_output_receiver(self, receiver: Callable[[str], None] | None) -> None:
        self._output_receiver = receiver

    def wait_for_terminal_turn(
        self,
        session_id: str,
        *,
        after: int = 0,
        timeout_s: float = 60.0,
        stall_timeout_s: float | None = None,
    ) -> SessionEventsTerminal:
        valid_session_id = _validate_session_id(session_id)
        initial_cursor = _validate_event_seq(after, label="after")
        timeout = _validate_timeout_s(timeout_s)
        stall_timeout = _validate_timeout_s(
            timeout if stall_timeout_s is None else stall_timeout_s
        )
        started_at = self._clock()
        hard_deadline = started_at + timeout
        stall_deadline = started_at + stall_timeout
        cursor = initial_cursor
        observed: list[Mapping[str, Any]] = []
        saw_terminal_event = False

        while True:
            self._health_check()
            remaining_s = max(
                0.0,
                min(hard_deadline, stall_deadline) - self._clock(),
            )
            wait_ms = min(_MAX_EVENTS_WAIT_MS, math.ceil(remaining_s * 1_000))
            response = self._client.session_events(
                valid_session_id,
                after=cursor,
                wait_ms=wait_ms,
            )
            self._health_check()
            body = self._validated_response(response, valid_session_id, cursor)
            if self._output_receiver is not None:
                self._output_receiver(valid_session_id)
            rows = body["events"]
            if not isinstance(rows, tuple):
                raise OsnativeLiveError("validated session events are not immutable")
            observed.extend(rows)
            previous_cursor = cursor
            for row in rows:
                is_waiting_user = (
                    row.get("type") == "tool/call"
                    and row.get("tool") == "ask_user_question"
                )
                if row.get("type") in {"turn/end", "idle", "error"} or is_waiting_user:
                    saw_terminal_event = True
            cursor = int(body["event_seq"])
            if cursor > previous_cursor:
                stall_deadline = self._clock() + stall_timeout

            if body["terminal"] is True and cursor > initial_cursor and saw_terminal_event:
                reason = body.get("terminal_reason")
                return SessionEventsTerminal(
                    session_id=valid_session_id,
                    before_event_seq=initial_cursor,
                    event_seq=cursor,
                    state=str(body["state"]),
                    terminal_reason=reason if isinstance(reason, str) else None,
                    events=tuple(observed),
                )
            now = self._clock()
            if now >= hard_deadline or now >= stall_deadline:
                cause = "hard_timeout" if now >= hard_deadline else "stalled"
                raise AgentTurnTimeout(
                    f"timed out waiting for terminal turn ({cause}) after event_seq "
                    f"{initial_cursor} for session {valid_session_id}; "
                    f"last_event_seq={cursor}; elapsed_s={now - started_at:.3f}; "
                    f"hard_timeout_s={timeout:g}; stall_timeout_s={stall_timeout:g}"
                )

    def wait_for_optional_terminal_turn(
        self,
        session_id: str,
        *,
        after: int = 0,
        activity_timeout_s: float = 10.0,
        terminal_timeout_s: float = 60.0,
        stall_timeout_s: float | None = None,
    ) -> SessionEventsTerminal | None:
        """Return ``None`` when a bounded quiet window has no Session activity.

        An ignored world event may either wake a matching monitor and end
        silently, or never match a monitor at all.  The evaluator must accept
        both without turning absence of a model turn into an environment
        failure.  Once any event is observed, however, this method waits the
        full terminal timeout so a slow model turn cannot be mistaken for
        silence.
        """

        valid_session_id = _validate_session_id(session_id)
        initial_cursor = _validate_event_seq(after, label="after")
        activity_timeout = _validate_timeout_s(activity_timeout_s)
        terminal_timeout = _validate_timeout_s(terminal_timeout_s)
        wait_ms = min(_MAX_EVENTS_WAIT_MS, math.ceil(activity_timeout * 1_000))
        self._health_check()
        response = self._client.session_events(
            valid_session_id,
            after=initial_cursor,
            wait_ms=wait_ms,
        )
        self._health_check()
        body = self._validated_response(response, valid_session_id, initial_cursor)
        if self._output_receiver is not None:
            self._output_receiver(valid_session_id)
        if int(body["event_seq"]) == initial_cursor:
            return None
        # Re-read from the original cursor.  The endpoint is an immutable,
        # ordered event stream, so this preserves complete barrier evidence.
        return self.wait_for_terminal_turn(
            valid_session_id,
            after=initial_cursor,
            timeout_s=terminal_timeout,
            stall_timeout_s=stall_timeout_s,
        )

    @staticmethod
    def _validated_response(
        response: AgentClientResponse,
        session_id: str,
        after: int,
    ) -> Mapping[str, Any]:
        if response.status_code != 200:
            code = response.body.get("error")
            suffix = f" ({code})" if isinstance(code, str) else ""
            raise OsnativeLiveError(
                f"session events request returned HTTP {response.status_code}{suffix}"
            )
        body = response.body
        if body.get("session_id") != session_id:
            raise OsnativeLiveError("session events response has the wrong session_id")
        event_seq = _validate_event_seq(body.get("event_seq"), label="response event_seq")
        if event_seq < after:
            raise OsnativeLiveError("session events response cursor regressed")
        active = body.get("active")
        terminal = body.get("terminal")
        if not isinstance(active, bool) or not isinstance(terminal, bool) or (active and terminal):
            raise OsnativeLiveError("session events response has invalid active/terminal state")
        state = body.get("state")
        if state not in {"pending", "active", "waiting_user", "idle", "error"}:
            raise OsnativeLiveError("session events response has invalid state")
        terminal_reason = body.get("terminal_reason")
        if terminal_reason not in {None, "waiting_user", "idle", "error"}:
            raise OsnativeLiveError("session events response has invalid terminal_reason")
        expected_active = state in {"pending", "active"}
        expected_reason = state if state in {"waiting_user", "idle", "error"} else None
        if active != expected_active or terminal != (not expected_active):
            raise OsnativeLiveError("session events state contradicts active/terminal")
        if terminal_reason != expected_reason:
            raise OsnativeLiveError("session events state contradicts terminal_reason")
        truncated = body.get("truncated")
        if not isinstance(truncated, bool):
            raise OsnativeLiveError("session events response has invalid truncated flag")
        if truncated:
            raise OsnativeLiveError("session events response is truncated before the requested cursor")
        raw_events = body.get("events")
        if not isinstance(raw_events, Sequence) or isinstance(raw_events, (str, bytes)):
            raise OsnativeLiveError("session events response events must be an array")
        events: list[Mapping[str, Any]] = []
        previous = after
        for raw_event in raw_events:
            event = _json_object(raw_event, label="session event")
            sequence = _validate_event_seq(event.get("event_seq"), label="session event_seq")
            if sequence <= previous or sequence > event_seq:
                raise OsnativeLiveError("session events are not strictly monotonic")
            previous = sequence
            events.append(event)
        if event_seq > after and (not events or previous != event_seq):
            raise OsnativeLiveError("session events response advanced cursor without complete events")
        return {**body, "events": tuple(events)}


class RuntimeTrajectoryObserver:
    def __init__(
        self,
        *,
        runs_root: str | Path | None = None,
        clock: Callable[[], float] = time.monotonic,
        sleep: Callable[[float], None] = time.sleep,
    ) -> None:
        self._runs_root = Path(runs_root or default_runtime_runs_root())
        self._clock = clock
        self._sleep = sleep

    @property
    def runs_root(self) -> Path:
        return self._runs_root

    def marker(self, session_id: str) -> TrajectoryMarker:
        directory = self._runs_root / session_id
        model_rows = _read_jsonl(directory / "model.jsonl")
        tool_rows = _read_jsonl(directory / "tools.jsonl")
        event_rows = _read_jsonl(directory / "events.jsonl")
        event_seq = 0
        for row in [*model_rows, *tool_rows]:
            value = row.get("event_seq")
            if isinstance(value, int):
                event_seq = max(event_seq, value)
        return TrajectoryMarker(
            session_id=session_id,
            event_seq=event_seq,
            model_lines=len(model_rows),
            tool_lines=len(tool_rows),
            event_lines=len(event_rows),
            activation_lines=len(_read_jsonl(directory / "activation.jsonl")),
        )

    def mark(self, session_id: str) -> TrajectoryMarker:
        return self.marker(session_id)

    def snapshot(
        self,
        session_id: str,
        *,
        after: TrajectoryMarker | None = None,
    ) -> Mapping[str, Any]:
        marker = after or TrajectoryMarker(
            session_id=session_id,
            event_seq=0,
            model_lines=0,
            tool_lines=0,
            event_lines=0,
        )
        directory = self._runs_root / marker.session_id
        model_rows = _read_jsonl(directory / "model.jsonl")
        tool_rows = _read_jsonl(directory / "tools.jsonl")
        event_rows = _read_jsonl(directory / "events.jsonl")
        activation_rows = _read_jsonl(directory / "activation.jsonl")
        model_delta = model_rows[marker.model_lines :]
        tool_delta = tool_rows[marker.tool_lines :]
        event_delta = event_rows[marker.event_lines :]
        return {
            "session_id": marker.session_id,
            "before": marker,
            "after": self.marker(marker.session_id),
            "assistant_messages": tuple(
                self._assistant_message(row)
                for row in model_delta
                if row.get("event_type") == "assistant/message"
            ),
            "tool_calls": tuple(
                self._tool_event(row)
                for row in tool_delta
                if row.get("event_type") == "tool/call"
            ),
            "tool_results": tuple(
                self._tool_event(row)
                for row in tool_delta
                if row.get("event_type") == "tool/result"
            ),
            "android_events": tuple(event_delta),
            "activation_decisions": tuple(activation_rows[marker.activation_lines :]),
            "metrics": _read_json(directory / "metrics.json"),
            "turn_end": next(
                (
                    row
                    for row in model_delta
                    if row.get("event_type") == "turn/end"
                    and isinstance(row.get("event_seq"), int)
                    and int(row["event_seq"]) > marker.event_seq
                ),
                None,
            ),
        }

    def wait_for_turn_end(
        self,
        marker: TrajectoryMarker,
        *,
        timeout_s: float = 60.0,
        poll_interval_s: float = 0.5,
    ) -> SessionTurnDelta:
        session_id = marker.session_id
        deadline = self._clock() + max(0.0, float(timeout_s))
        interval = max(0.01, float(poll_interval_s))
        while True:
            snapshot = self._snapshot(marker)
            if snapshot is not None:
                return snapshot
            if self._clock() >= deadline:
                raise OsnativeLiveError(
                    f"timed out waiting for turn/end after event_seq {marker.event_seq} "
                    f"for session {session_id}"
                )
            self._sleep(interval)

    def _snapshot(self, marker: TrajectoryMarker) -> SessionTurnDelta | None:
        snapshot = self.snapshot(marker.session_id, after=marker)
        turn_end = snapshot.get("turn_end")
        if not isinstance(turn_end, Mapping):
            return None
        return SessionTurnDelta(
            session_id=marker.session_id,
            before=marker,
            after=snapshot["after"],
            assistant_messages=snapshot["assistant_messages"],
            tool_calls=snapshot["tool_calls"],
            tool_results=snapshot["tool_results"],
            android_events=snapshot["android_events"],
            metrics=snapshot["metrics"],
            turn_end=turn_end,
        )

    @staticmethod
    def _tool_event(row: Mapping[str, Any]) -> ToolEvent:
        data = row.get("data")
        tool_data = data if isinstance(data, Mapping) else {}
        return ToolEvent(
            event_seq=int(row.get("event_seq"))
            if isinstance(row.get("event_seq"), int)
            else -1,
            event_type=str(row.get("event_type") or ""),
            name=str(tool_data.get("name")) if isinstance(tool_data.get("name"), str) else None,
            turn=int(tool_data.get("turn"))
            if isinstance(tool_data.get("turn"), int)
            else None,
            step=int(tool_data.get("step"))
            if isinstance(tool_data.get("step"), int)
            else None,
            raw=row,
        )

    @staticmethod
    def _assistant_message(row: Mapping[str, Any]) -> AssistantTurnMessage:
        data = row.get("data")
        message_data = data if isinstance(data, Mapping) else {}
        return AssistantTurnMessage(
            event_seq=int(row.get("event_seq"))
            if isinstance(row.get("event_seq"), int)
            else -1,
            turn=int(message_data.get("turn"))
            if isinstance(message_data.get("turn"), int)
            else None,
            step=int(message_data.get("step"))
            if isinstance(message_data.get("step"), int)
            else None,
            text=_assistant_text(row),
            raw=row,
        )
