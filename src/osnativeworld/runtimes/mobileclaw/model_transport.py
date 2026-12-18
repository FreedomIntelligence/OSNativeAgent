"""Run the pinned model client with the approved HTTP envelope and accounting.

The original FunctionHubLocal._call_api bytecode builds and parses requests.
Only its local requests.post binding applies configured deadlines, cancellation
and attempt recording. Requests itself still owns JSON encoding and HTTP headers.
"""
from __future__ import annotations

import base64
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import threading
import time
from types import FunctionType, MethodType, SimpleNamespace
import uuid

import requests

from osnativeworld.runtimes.openai_compat import OpenAICompatibleTransport, OpenAICompatibleTransportError
from osnativeworld.runtimes.request_accounting import token_evidence


def chat_endpoint(config):
    base = config.base_url.rstrip("/")
    if base.endswith("/chat/completions"):
        return base
    return base + ("/chat/completions" if base.endswith("/v1") else "/v1/chat/completions")


class EmptyModelResponseRetriesExhausted(OpenAICompatibleTransportError):
    """Every admitted HTTP attempt returned an observed empty response."""


class TimeoutModelResponseRetriesExhausted(OpenAICompatibleTransportError):
    """The bounded HTTP sequence failed, including at least one timeout."""


class ModelRequestTimeout(OpenAICompatibleTransportError):
    """A typed timeout from the parent deadline or isolated HTTP worker."""


def empty_response(response, decoded):
    """Recognize empty bodies/chat answers, not malformed or non-text output."""
    if not response.content.strip():
        return True
    if response.status_code != 200 or not isinstance(decoded, dict) or decoded.get("error"):
        return False
    choices = decoded.get("choices")
    if not isinstance(choices, list):
        return False
    for choice in choices:
        if not isinstance(choice, dict) or not isinstance(choice.get("message"), dict):
            return False
        message = choice["message"]
        # Tool calls, refusals and reasoning are outputs, even without text.
        if any(value for key, value in message.items() if key not in {"role", "content"}):
            return False
        content = message.get("content")
        if content is not None and (not isinstance(content, str) or content.strip()):
            return False
    return True


class NativeMobileClawModel:
    def __init__(self, hub, config, *, on_attempt, redact=lambda value: value):
        self.config, self.on_attempt, self.redact = config, on_attempt, redact
        self.endpoint = chat_endpoint(config)
        self._cancelled = threading.Event()
        self._lock = threading.Lock()
        self.last_response = None
        original = hub._call_api.__func__
        namespace = dict(original.__globals__)
        namespace["requests"] = SimpleNamespace(post=self._post, exceptions=requests.exceptions)
        logger = namespace["logger"]
        namespace["logger"] = SimpleNamespace(
            debug=lambda text: logger.debug(self._safe_error(text)),
            error=lambda text: logger.error(self._safe_error(text)),
        )
        cloned = FunctionType(original.__code__, namespace, original.__name__,
                              original.__defaults__, original.__closure__)
        cloned.__kwdefaults__ = original.__kwdefaults__
        self.upstream_call = MethodType(cloned, hub)

    def _safe_error(self, value):
        text = str(self.redact(str(value)))
        return text.replace(self.config.api_key, "<redacted:API_KEY>") if self.config.api_key else text

    def cancel_pending_requests(self):
        self._cancelled.set()

    def _check_active(self):
        if self._cancelled.is_set():
            raise OpenAICompatibleTransportError("model_request_cancelled")

    def call_api(self, messages, *, model_name=None, api_name="api_call"):
        with self._lock:
            self._check_active()
            self._attempts = 0
            self._empty_attempts = 0
            self._timeout_attempts = 0
            self._fatal = False
            self._last_error = "model response has no parseable content"
            self._logical_id = uuid.uuid4().hex
            self.last_response = None
            text = self.upstream_call(messages, model_name=model_name,
                                      retry=max(1, self.config.max_retries), api_name=api_name)
            self._check_active()
            if text is None or self.last_response is None:
                if self._attempts == max(1, self.config.max_retries) and self._timeout_attempts:
                    raise TimeoutModelResponseRetriesExhausted(
                        f"model response retries exhausted after {self._attempts} HTTP attempts "
                        f"({self._timeout_attempts} timeouts): {self._last_error}")
                if self._attempts == self._empty_attempts == max(1, self.config.max_retries):
                    raise EmptyModelResponseRetriesExhausted(
                        f"empty model response after {self._attempts} HTTP attempts")
                raise OpenAICompatibleTransportError(
                    f"model request failed after {self._attempts} attempt(s): {self._last_error}")
            return text

    def _post(self, url, *, headers, json: dict, timeout):
        self._check_active()
        if self._fatal:
            raise OpenAICompatibleTransportError(self._last_error)
        if url != self.endpoint or json.get("model") != self.config.model:
            raise OpenAICompatibleTransportError("Unregistered MobileClaw model endpoint or model")
        if self._attempts:
            self._cancelled.wait(min(2 ** (self._attempts - 1), 8))
            self._check_active()
        payload = dict(json)
        if self.config.max_tokens is not None:
            payload["max_tokens"] = self.config.max_tokens
        # PreparedRequest uses the same serializer as the actual requests.post.
        body = requests.Request("POST", url, headers=headers, json=payload).prepare().body
        self._attempts += 1
        event = {"protocol": "osnativeworld.model_http_attempt.v1", "transport": "upstream_requests",
                 "logical_request_id": self._logical_id, "attempt_id": uuid.uuid4().hex,
                 "attempt": self._attempts, "endpoint": url, "api_format": "chat_completions",
                 "request_model": self.config.model, "request_sha256": hashlib.sha256(body).hexdigest(),
                 "request_bytes": len(body), "timeout_seconds": self.config.timeout_seconds}
        started = time.monotonic()
        status, ids, decoded = None, {}, None
        response_is_empty, response_bytes = False, None
        failure_kind = None
        self.last_response = None
        self.on_attempt({**event, "phase": "started", "recorded_at_ms": int(time.time() * 1000)})
        try:
            response = self._request(url, headers, payload)
            status = response.status_code
            response_bytes = len(response.content)
            ids = {key.lower(): self._safe_error(value)[:256] for key, value in response.headers.items()
                   if key.lower() in {"x-request-id", "request-id", "x-oneapi-request-id",
                                      "x-shellapi-request-id", "apim-request-id", "eo-log-uuid"}}
            try:
                decoded = response.json()
            except ValueError:
                pass
            response_is_empty = empty_response(response, decoded)
            if response_is_empty:
                self._empty_attempts += 1
            if status != 200:
                self._last_error = self._safe_error(f"HTTP {status}: {response.text[:2000]}")
                if ids:
                    self._last_error += f" request_ids={ids}"
                self._fatal = status not in OpenAICompatibleTransport.TRANSIENT_HTTP_CODES
                provider_error = decoded.get("error") if isinstance(decoded, dict) else None
                if (self.config.model == "wisewk-gui" and status == 403
                        and isinstance(provider_error, dict)
                        and provider_error.get("code") == "insufficient_user_quota"):
                    # A confirmed prepaid-balance rejection needs an account
                    # change, not another identical request. Keep the approved
                    # retry envelope for transient failures and other 403s.
                    self._fatal = True
            elif response_is_empty:
                # The upstream parser accepts a blank string as a completed
                # call; reject it here so the same bounded HTTP loop retries.
                raise OpenAICompatibleTransportError("empty model response")
            elif not isinstance(decoded, dict) or not decoded.get("model"):
                raise OpenAICompatibleTransportError("model response has no model identity or valid JSON")
            else:
                self.last_response = decoded
                self._last_error = "model response has no parseable content"
            return response
        except (OSError, OpenAICompatibleTransportError) as exc:
            self._last_error = self._safe_error(exc)
            if (isinstance(exc, (ModelRequestTimeout, TimeoutError, requests.exceptions.Timeout))
                    or str(exc) == "model_request_wall_clock_timeout"):
                failure_kind = "timeout"
                self._timeout_attempts += 1
            raise
        finally:
            self.on_attempt({**event, "phase": "finished", "http_status": status,
                             "provider_request_ids": ids, "recorded_at_ms": int(time.time() * 1000),
                             "elapsed_seconds": round(time.monotonic() - started, 6),
                             "response_empty": response_is_empty, "response_body_bytes": response_bytes,
                             "failure_kind": failure_kind,
                             "outcome": "response_received" if status == 200 else "failed",
                             "response_model": decoded.get("model") if isinstance(decoded, dict) else None,
                             "usage": token_evidence(decoded),
                             **({"error": self._last_error} if status != 200 else {})})

    def _request(self, url, headers, payload):
        deadline = time.monotonic() + self.config.timeout_seconds
        data = json.dumps({"url": url, "headers": headers, "payload": payload,
                           "timeout_s": self.config.timeout_seconds}).encode("utf-8")
        with subprocess.Popen([sys.executable, str(Path(__file__).with_name("http_worker.py"))],
                              stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL) as process:
            try:
                while True:
                    self._check_active()
                    remaining = deadline - time.monotonic()
                    if remaining <= 0:
                        raise ModelRequestTimeout("model_request_wall_clock_timeout")
                    try:
                        output, _ = process.communicate(data, timeout=min(0.1, remaining))
                        break
                    except subprocess.TimeoutExpired:
                        data = None
                self._check_active()
                if time.monotonic() >= deadline:
                    raise ModelRequestTimeout("model_request_wall_clock_timeout")
            except BaseException:
                process.kill()
                process.communicate()
                raise
            if process.returncode:
                raise OpenAICompatibleTransportError(f"MobileClaw HTTP worker exited ({process.returncode})")
        result = json.loads(output)
        if "transport_error" in result:
            if result.get("transport_timeout") is True:
                raise ModelRequestTimeout(self._safe_error(result["transport_error"]))
            raise OpenAICompatibleTransportError(self._safe_error(result["transport_error"]))
        response = requests.Response()
        response.status_code = result["status"]
        response.headers.update(result["headers"])
        response.encoding = result["encoding"]
        response._content = base64.b64decode(result["body_b64"], validate=True)
        response._content_consumed = True
        response.url = url
        return response
