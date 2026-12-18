from __future__ import annotations

import base64
import contextlib
import contextvars
import http.client
import hashlib
import io
import json
import signal
import subprocess
import sys
import threading
import time
import uuid
from dataclasses import dataclass, replace
from pathlib import Path
from typing import Any, Callable, Mapping, Protocol, Sequence
from urllib import error, request

from osnativeworld.core.tool_gateway import ToolGateway
from osnativeworld.core.types import ActivationSnapshot, RunResult
from osnativeworld.model_config import ModelConfig
from osnativeworld.runtimes.structured_tool import OpenAIToolModelClient, StructuredToolRuntime
from osnativeworld.runtimes.request_accounting import jsonl_attempt_recorder, token_evidence


class OpenAICompatibleTransportError(RuntimeError):
    pass


UrlOpen = Callable[..., Any]
_DEFAULT_URLOPEN = request.urlopen


def _is_upstream_http_400(raw: str) -> bool:
    """Recognize the observed gateway failure without retrying bad parameters."""
    try:
        payload = json.loads(raw)
    except (ValueError, TypeError):
        return False
    failure = payload.get("error") if isinstance(payload, dict) else None
    return (
        isinstance(failure, dict)
        and failure.get("message") == "Upstream request failed"
        and failure.get("type") == "invalid_request_error"
        and failure.get("param") in (None, "")
        and failure.get("code") in (None, "")
    )


@contextlib.contextmanager
def _request_wall_clock_timeout(seconds: float):
    """Enforce a total POSIX wall-clock bound around connect and body read.

    ``urllib`` forwards its timeout to the socket.  That timeout can be reset by
    incremental response bytes, so a provider that trickles a response may keep
    ``response.read()`` alive beyond the activation envelope.  Formal benchmark
    agents call the transport from their subprocess main thread on Linux, where
    an interval timer provides the missing hard bound.  Other environments keep
    urllib's ordinary socket timeout as a compatibility fallback.
    """

    timeout = float(seconds)
    supported = (
        timeout > 0
        and hasattr(signal, "setitimer")
        and threading.current_thread() is threading.main_thread()
    )
    if not supported:
        yield
        return

    previous_handler = signal.getsignal(signal.SIGALRM)
    previous_timer = signal.getitimer(signal.ITIMER_REAL)
    started = time.monotonic()

    def raise_timeout(_signum, _frame) -> None:
        raise TimeoutError("model_request_wall_clock_timeout")

    signal.signal(signal.SIGALRM, raise_timeout)
    signal.setitimer(signal.ITIMER_REAL, timeout)
    try:
        yield
    finally:
        signal.setitimer(signal.ITIMER_REAL, 0.0)
        signal.signal(signal.SIGALRM, previous_handler)
        previous_delay, previous_interval = previous_timer
        if previous_delay > 0:
            remaining = max(0.000001, previous_delay - (time.monotonic() - started))
            signal.setitimer(signal.ITIMER_REAL, remaining, previous_interval)


class EpisodeBudgetLike(Protocol):
    def begin_model_call(self) -> int: ...
    def record_model_usage(self, usage: Mapping[str, Any] | None) -> None: ...
    def record_activation(self, activation_id: str) -> None: ...
    def record_tool_calls(
        self, names: Sequence[str], *, automatic: bool = False
    ) -> None: ...


class OpenAICompatibleTransport:
    """Project-owned, stateless OpenAI-compatible HTTP transport.

    The transport deliberately supports only the chat-completions contract used
    by ``OpenAIToolModelClient``. It owns no conversation history, tool registry,
    Android controller, or retrying side-effect loop; all of those semantics stay
    inside OSNativeWorld.
    """

    # Some compatible gateways issue short-lived 401/403 responses while an
    # upstream route or credential replica is being refreshed. Keep retries
    # finite and at the HTTP request boundary, so no completed Android tool
    # action is replayed.
    TRANSIENT_HTTP_CODES = frozenset({401, 403, 408, 409, 429, 500, 502, 503, 504})

    def __init__(
        self,
        config: ModelConfig,
        *,
        urlopen: UrlOpen = request.urlopen,
        sleeper: Callable[[float], None] = time.sleep,
        clock: Callable[[], float] = time.monotonic,
        retry_initial_delay_s: float = 1.0,
        retry_max_delay_s: float = 8.0,
        retry_budget_s: float | None = None,
        retry_upstream_http_400: bool = False,
        on_retry: Callable[[Mapping[str, Any]], None] | None = None,
        on_attempt: Callable[[Mapping[str, Any]], None] | None = None,
        isolated_http: bool = False,
    ) -> None:
        api_format = (config.api_format or "chat_completions").strip().lower().replace("-", "_")
        if api_format in {"chat", "chat_completion"}:
            api_format = "chat_completions"
        if api_format != "chat_completions":
            raise OpenAICompatibleTransportError(
                "OSNativeWorld native transport currently requires OPENAI_API_FORMAT=chat_completions"
            )
        self.config = config
        self._urlopen = urlopen
        self._sleeper = sleeper
        if retry_initial_delay_s < 0 or retry_max_delay_s < retry_initial_delay_s:
            raise ValueError("invalid retry delay bounds")
        if retry_budget_s is not None and retry_budget_s <= 0:
            raise ValueError("retry budget must be positive")
        self._clock = clock
        self._retry_initial_delay_s = retry_initial_delay_s
        self._retry_max_delay_s = retry_max_delay_s
        self._retry_budget_s = retry_budget_s
        self._retry_upstream_http_400 = retry_upstream_http_400
        self._on_retry = on_retry
        self._on_attempt = on_attempt
        self._response_metadata = contextvars.ContextVar('http_response_metadata', default=None)
        self._request_budget = contextvars.ContextVar('openai_compatible_request_budget', default=None)
        # Injected openers retain their caller-owned test/transport semantics.
        # The real urllib path can run in a killable, stdlib-only HTTP worker.
        self._isolated_http = isolated_http and urlopen is _DEFAULT_URLOPEN
        self._cancelled = threading.Event()

    def cancel_pending_requests(self) -> None:
        """Stop this actor's HTTP work and backoff; do not start later attempts."""
        self._cancelled.set()

    def _raise_if_cancelled(self) -> None:
        if self._cancelled.is_set():
            raise OpenAICompatibleTransportError("model_request_cancelled")

    def _request_bytes(self, http_request: request.Request, timeout: float) -> bytes:
        from osnativeworld.request_limit import limited_request
        with limited_request():
            return self._request_bytes_admitted(http_request, timeout)

    def _request_bytes_admitted(self, http_request: request.Request, timeout: float) -> bytes:
        if self._isolated_http:
            return self._isolated_request_bytes(http_request, timeout)
        with _request_wall_clock_timeout(timeout):
            try:
                with self._urlopen(http_request, timeout=timeout) as response:
                    self._set_response_metadata(getattr(response, 'status', getattr(response, 'code', None)), getattr(response, 'headers', {}))
                    return response.read()
            except error.HTTPError as exc:
                # Read and close error bodies inside the same deadline as
                # successful bodies. The retry layer only sees memory bytes.
                try:
                    buffered = error.HTTPError(
                        exc.url, exc.code, exc.reason, exc.headers, io.BytesIO(exc.read()),
                    )
                finally:
                    exc.close()
                raise buffered from None

    def _isolated_request_bytes(self, http_request: request.Request, timeout: float) -> bytes:
        deadline = time.monotonic() + timeout
        worker_input = json.dumps({
            "url": http_request.full_url,
            "headers": dict(http_request.header_items()),
            "body_b64": base64.b64encode(http_request.data or b"").decode("ascii"),
            "timeout_s": timeout,
        }).encode("utf-8")
        self._raise_if_cancelled()
        with subprocess.Popen(
            [sys.executable, str(Path(__file__).with_name("http_request_worker.py"))],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
        ) as process:
            try:
                while True:
                    self._raise_if_cancelled()
                    remaining = deadline - time.monotonic()
                    if remaining <= 0:
                        raise TimeoutError("model_request_wall_clock_timeout")
                    try:
                        stdout, _ = process.communicate(worker_input, timeout=min(0.1, remaining))
                        break
                    except subprocess.TimeoutExpired:
                        worker_input = None
                self._raise_if_cancelled()
                if time.monotonic() >= deadline:
                    raise TimeoutError("model_request_wall_clock_timeout")
            except BaseException:
                process.kill()
                process.communicate()
                raise
            if process.returncode:
                raise OSError(f"HTTP worker exited ({process.returncode})")
        result = json.loads(stdout)
        if "transport_error" in result:
            raise OSError(str(result["transport_error"]))
        body = base64.b64decode(result["body_b64"], validate=True)
        status = int(result["status"])
        self._set_response_metadata(status, dict(result['headers']))
        if result["http_error"]:
            raise error.HTTPError(
                http_request.full_url, status, "HTTP request failed",
                dict(result["headers"]), io.BytesIO(body),
            )
        return body

    def _set_response_metadata(self, status, headers):
        ids = {name.lower(): str(value)[:256] for name, value in headers.items()
               if name.lower() in {'x-request-id', 'request-id', 'x-shellapi-request-id',
                                  'x-oneapi-request-id', 'apim-request-id', 'eo-log-uuid'}}
        if self.config.api_key:
            ids = {key: value.replace(self.config.api_key, '<redacted:API_KEY>') for key, value in ids.items()}
        self._response_metadata.set({'http_status': status, 'provider_request_ids': ids})

    @contextlib.contextmanager
    def request_budget(self, *, max_attempts: int, timeout_s: float):
        """Share one finite envelope across a request and its format repair."""
        if max_attempts < 1 or timeout_s <= 0:
            raise ValueError('request budget must be positive')
        budget = {'remaining': max_attempts, 'deadline': self._clock() + timeout_s}
        token = self._request_budget.set(budget)
        try:
            yield
        finally:
            self._request_budget.reset(token)

    @property
    def endpoint(self) -> str:
        base = self.config.base_url.rstrip("/")
        if base.endswith("/chat/completions"):
            return base
        if base.endswith("/v1"):
            return f"{base}/chat/completions"
        return f"{base}/v1/chat/completions"

    def chat_completion(
        self,
        *,
        messages: list[dict[str, Any]],
        tools: list[dict[str, Any]] | None = None,
        tool_choice: str | dict[str, Any] | None = None,
        temperature: float | None = 0.0,
        max_tokens: int | None = None,
    ) -> dict[str, Any]:
        self._raise_if_cancelled()
        payload: dict[str, Any] = {
            "model": self.config.model,
            "messages": messages,
        }
        if temperature is not None:
            payload["temperature"] = temperature
        if max_tokens is not None:
            payload["max_tokens"] = max_tokens
        if tools:
            payload["tools"] = tools
        if tool_choice is not None:
            payload["tool_choice"] = tool_choice
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        attempts = max(1, self.config.max_retries)
        deadline = (
            self._clock() + self._retry_budget_s
            if self._retry_budget_s is not None else None
        )
        budget = self._request_budget.get()
        if budget is not None:
            attempts = min(attempts, budget['remaining'])
            deadline = min(deadline, budget['deadline']) if deadline is not None else budget['deadline']
        attempts_started = 0
        logical_id = uuid.uuid4().hex
        last_error = "request_failed"
        for attempt in range(attempts):
            self._raise_if_cancelled()
            timeout = self.config.timeout_seconds
            if deadline is not None:
                remaining = deadline - self._clock()
                if remaining <= 0:
                    break
                timeout = min(timeout, remaining)
            attempts_started += 1
            if budget is not None:
                budget['remaining'] -= 1
            http_status = None
            retry_reason = "transport_failure"
            request_ids: dict[str, str] = {}
            http_request = request.Request(
                self.endpoint,
                data=body,
                headers={
                    "Authorization": f"Bearer {self.config.api_key}",
                    "Content-Type": "application/json",
                    "User-Agent": "OSNativeWorld/1.0",
                },
                method="POST",
            )
            attempt_started = self._clock()
            event = {'protocol': 'osnativeworld.model_http_attempt.v1',
                     'logical_request_id': logical_id, 'attempt_id': uuid.uuid4().hex,
                     'attempt': attempts_started, 'request_sha256': hashlib.sha256(body).hexdigest(),
                     'endpoint': self.endpoint, 'api_format': 'chat_completions', 'request_model': self.config.model}
            metadata_token = self._response_metadata.set(None)
            decoded = None
            outcome = 'failed'
            if self._on_attempt is not None:
                self._on_attempt({**event, 'phase': 'started', 'recorded_at_ms': int(time.time() * 1000)})
            try:
                raw = self._request_bytes(http_request, timeout).decode("utf-8")
                self._raise_if_cancelled()
                decoded = json.loads(raw)
                if not isinstance(decoded, dict):
                    raise OpenAICompatibleTransportError("model response must be a JSON object")
                response_model = decoded.get("model")
                if not isinstance(response_model, str) or not response_model.strip():
                    raise OpenAICompatibleTransportError(
                        "model response is missing the required model identity"
                    )
                response_model = response_model.strip()
                # The experiment identity is the exact outbound request model.
                # Compatible gateways may expose the selected deployment or
                # dated snapshot in ``response.model``.  Keep that provider
                # value intact for trajectory/provenance reporting, but do not
                # silently substitute it into later requests and do not reject
                # an otherwise valid response merely because its label differs.
                outcome = 'response_received'
                return decoded
            except error.HTTPError as exc:
                raw = exc.read().decode("utf-8", errors="replace")
                http_status = exc.code
                self._set_response_metadata(exc.code, exc.headers or {})
                if self.config.api_key:
                    raw = raw.replace(self.config.api_key, "<redacted:API_KEY>")
                last_error = f"HTTP {exc.code}: {raw}"
                for name, value in (exc.headers.items() if exc.headers else ()):
                    if name.lower() in {
                        "x-request-id", "request-id", "x-shellapi-request-id",
                        "x-oneapi-request-id", "apim-request-id", "eo-log-uuid",
                    }:
                        if self.config.api_key:
                            value = value.replace(self.config.api_key, "<redacted:API_KEY>")
                        request_ids[name.lower()] = value[:256]
                if request_ids:
                    last_error += " request_ids=" + json.dumps(request_ids, sort_keys=True)
                upstream_http_400 = (
                    self._retry_upstream_http_400
                    and exc.code == 400
                    and _is_upstream_http_400(raw)
                )
                retry_reason = "upstream_http_400" if upstream_http_400 else "transient_http_status"
                if exc.code not in self.TRANSIENT_HTTP_CODES and not upstream_http_400:
                    raise OpenAICompatibleTransportError(last_error) from exc
            # ``urllib`` can surface an upstream connection drop directly as
            # ``http.client.RemoteDisconnected`` instead of wrapping it in
            # ``URLError``.  It is still a request-boundary transport failure:
            # no assistant response or Android action has occurred, so the
            # identical model request is safe to retry.
            except (error.URLError, TimeoutError, OSError, http.client.HTTPException) as exc:
                last_error = f"request_failed:{exc}"
                if self.config.api_key:
                    last_error = last_error.replace(self.config.api_key, "<redacted:API_KEY>")
            except json.JSONDecodeError as exc:
                raise OpenAICompatibleTransportError("model returned invalid JSON") from exc
            finally:
                metadata = self._response_metadata.get() or {'http_status': None, 'provider_request_ids': {}}
                self._response_metadata.reset(metadata_token)
                if self._on_attempt is not None:
                    self._on_attempt({**event, **metadata, 'phase': 'finished', 'outcome': outcome,
                        'recorded_at_ms': int(time.time() * 1000), 'elapsed_seconds': round(self._clock() - attempt_started, 6),
                        'response_id': decoded.get('id') if isinstance(decoded, dict) else None,
                        'response_model': decoded.get('model') if isinstance(decoded, dict) else None,
                        'usage': token_evidence(decoded)})
            if attempt + 1 < attempts:
                delay = min(self._retry_initial_delay_s * 2 ** attempt, self._retry_max_delay_s)
                if deadline is not None and self._clock() + delay >= deadline:
                    break
                if self._on_retry is not None:
                    self._on_retry({
                        "attempt": attempts_started,
                        "next_attempt": attempts_started + 1,
                        "delay_s": delay,
                        "http_status": http_status,
                        "retry_reason": retry_reason,
                        "request_ids": request_ids,
                        "error": last_error[:2000],
                        "request_sha256": hashlib.sha256(body).hexdigest(),
                        "model": self.config.model,
                    })
                if self._sleeper is time.sleep:
                    self._cancelled.wait(delay)
                    self._raise_if_cancelled()
                else:
                    self._sleeper(delay)
        raise OpenAICompatibleTransportError(
            f"model request failed after {attempts_started} attempt(s): {last_error}"
        )


def model_config_within_activation_deadline(
    config: ModelConfig,
    deadline_ms: int,
) -> ModelConfig:
    """Bound each request and retry sequence to one activation envelope."""

    deadline_seconds = max(1.0, int(deadline_ms) / 1_000 - 1.0)
    request_timeout = min(config.timeout_seconds, deadline_seconds)
    configured_attempts = max(1, int(config.max_retries))
    attempts = configured_attempts
    while attempts > 1:
        backoff_seconds = sum(min(2 ** index, 8) for index in range(attempts - 1))
        if attempts * request_timeout + backoff_seconds <= deadline_seconds:
            break
        attempts -= 1
    return replace(
        config,
        timeout_seconds=request_timeout,
        max_retries=attempts,
        api_format=config.api_format or "chat_completions",
    )


@dataclass
class OSNativeModelRuntime:
    """OSNativeWorld-owned structured model runtime with no external harness."""

    gateway: ToolGateway
    config: ModelConfig
    step_budget: int = 8
    deadline_ms: int = 120_000
    screenshot_artifact_roots: tuple[Path, ...] = ()
    trace_dir: Path | None = None
    budget_ledger: EpisodeBudgetLike | None = None
    task_time_provider: Callable[[], Mapping[str, Any]] | None = None
    public_app_directory: tuple[Mapping[str, Any], ...] = ()

    name = "osnative_structured"
    version = "osnative_structured.v1"

    def __post_init__(self) -> None:
        self.step_budget = max(1, self.step_budget)
        self.deadline_ms = max(1, self.deadline_ms)
        # A step budget is a maximum number of turns, not a promise that every
        # turn will be used. Bound a request and its configured retry sequence
        # by the activation envelope instead of silently forcing one attempt.
        self.effective_config = model_config_within_activation_deadline(
            self.config,
            self.deadline_ms,
        )
        transport = OpenAICompatibleTransport(self.effective_config, on_attempt=(
            jsonl_attempt_recorder(Path(self.trace_dir) / 'model-http.jsonl', 'agent') if self.trace_dir is not None else None))
        model = OpenAIToolModelClient(
            transport,
            self.effective_config,
            screenshot_artifact_roots=tuple(
                Path(path) for path in self.screenshot_artifact_roots
            ),
            trace_dir=(Path(self.trace_dir) if self.trace_dir is not None else None),
            budget_ledger=self.budget_ledger,
            task_time_provider=self.task_time_provider,
            public_app_directory=self.public_app_directory,
        )
        self._runtime = StructuredToolRuntime(
            self.gateway,
            model,
            step_budget=self.step_budget,
            deadline_ms=self.deadline_ms,
            trace_dir=(Path(self.trace_dir) if self.trace_dir is not None else None),
            budget_ledger=self.budget_ledger,
        )

    def run(self, activation: ActivationSnapshot) -> RunResult:
        return self._runtime.run(activation)

    def compatibility_report(self) -> dict[str, object]:
        return {
            "runtime": self.name,
            "runtime_version": self.version,
            "integration_boundary": "osnativeworld_owned_model_transport_and_tool_loop",
            "publication_dependency": "python_standard_library_only",
            "effective_api_format": self.effective_config.api_format,
            "transport_timeout_seconds": self.effective_config.timeout_seconds,
            "transport_max_retries": self.effective_config.max_retries,
        }
