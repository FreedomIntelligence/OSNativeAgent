from __future__ import annotations

import importlib.util
import json
import os
import re
import sys
import threading
import time
import uuid
import xml.etree.ElementTree as ET
from dataclasses import dataclass, replace
from http.server import HTTPServer
from pathlib import Path
from typing import Any, Callable, Mapping
from urllib import parse, request

from osnativeworld.model_config import ModelConfig

from .adapter import PhoneHarnessCompatibilityError, PhoneHarnessTransport
from .compatibility import ExternalPhoneHarnessInfo, inspect_external_phoneharness


@dataclass(frozen=True)
class GuiRunResult:
    ok: bool
    steps: int
    actions: tuple[Mapping[str, Any], ...]
    final_nodes: tuple[Mapping[str, Any], ...]
    error: str | None = None


class LocalPhoneHarnessGuiProxy:
    """Run the pinned external GUI proxy on loopback rather than 0.0.0.0."""

    def __init__(self, info: ExternalPhoneHarnessInfo, *, serial: str, adb: str, port: int = 0):
        script = info.root / "scripts" / "gui_proxy.py"
        if not script.is_file():
            raise FileNotFoundError(f"PhoneHarness GUI proxy not found: {script}")
        module_name = f"_osnativeworld_phoneharness_gui_proxy_{info.revision[:12]}"
        spec = importlib.util.spec_from_file_location(module_name, script)
        if spec is None or spec.loader is None:
            raise PhoneHarnessCompatibilityError("cannot load external PhoneHarness GUI proxy")
        module = importlib.util.module_from_spec(spec)
        sys.modules[module_name] = module
        spec.loader.exec_module(module)
        upstream_handler = getattr(module, "GUIProxyHandler", None)
        if upstream_handler is None:
            raise PhoneHarnessCompatibilityError("external GUIProxyHandler is missing")
        class LoopbackHandler(upstream_handler):
            def _handle_keyevent(self, key: str) -> None:
                # Pinned upstream sends the same key twice. Normalize this at
                # the single compatibility boundary instead of patching it.
                result = self._adb_shell(f"input keyevent {key}")
                self._json_response({
                    "ok": result["exit_code"] == 0,
                    "action": "keyevent",
                    "key": key,
                    "exit_code": result["exit_code"],
                })

        LoopbackHandler.serial = serial
        adb_dir = str(Path(adb).resolve().parent)
        os.environ["PATH"] = adb_dir + os.pathsep + os.environ.get("PATH", "")
        self._server = HTTPServer(("127.0.0.1", port), LoopbackHandler)
        self._thread = threading.Thread(target=self._server.serve_forever, daemon=True)

    @property
    def url(self) -> str:
        return f"http://127.0.0.1:{self._server.server_port}"

    def __enter__(self) -> "LocalPhoneHarnessGuiProxy":
        self._thread.start()
        return self

    def __exit__(self, *_: Any) -> None:
        self._server.shutdown()
        self._server.server_close()
        self._thread.join(timeout=5)


class BoundedPhoneHarnessGuiAdapter:
    """Local-only GUI loop with OSNative-owned actions and deterministic verification."""

    def __init__(
        self,
        config: ModelConfig,
        *,
        phoneharness_root: str | Path,
        proxy_url: str,
        allow_unlicensed_local: bool = False,
    ) -> None:
        self.info = inspect_external_phoneharness(phoneharness_root)
        if not self.info.revision_matches_pin:
            raise PhoneHarnessCompatibilityError("PhoneHarness GUI revision does not match the asset pin")
        if not allow_unlicensed_local:
            raise PhoneHarnessCompatibilityError("PhoneHarness GUI adapter is local-only and requires explicit opt-in")
        self.config = replace(config, timeout_seconds=min(config.timeout_seconds, 30.0), max_retries=1)
        self.transport = PhoneHarnessTransport(self.info, self.config)
        self.proxy_url = proxy_url.rstrip("/")

    def run(
        self,
        goal: str,
        *,
        verifier: Callable[[tuple[Mapping[str, Any], ...]], bool],
        max_steps: int = 8,
        on_event: Callable[[Mapping[str, Any]], None] | None = None,
    ) -> GuiRunResult:
        emit = on_event or (lambda _event: None)
        actions: list[Mapping[str, Any]] = []
        last_nodes: tuple[Mapping[str, Any], ...] = ()
        for step in range(1, max_steps + 1):
            screenshot = self._get("/screenshot")
            hierarchy = self._get("/ui_dump")
            if not screenshot.get("ok") or not hierarchy.get("ok"):
                error = f"GUI proxy observation failed: screenshot={screenshot.get('error')}, ui={hierarchy.get('error')}"
                emit({"type": "error", "step": step, "error": error})
                return GuiRunResult(False, step - 1, tuple(actions), last_nodes, error)
            last_nodes = _visible_nodes(str(hierarchy.get("content", "")))
            if verifier(last_nodes):
                emit({"type": "verified", "step": step, "reason": "deterministic_ui_verifier"})
                return GuiRunResult(True, step - 1, tuple(actions), last_nodes)
            messages = _gui_messages(goal, last_nodes, actions, str(screenshot["base64"]))
            request_args: dict[str, Any] = {
                "messages": messages,
                "tools": _gui_tools(),
                "tool_choice": "required",
                "temperature": 0.0,
            }
            if self.config.max_tokens is not None:
                request_args["max_tokens"] = min(512, self.config.max_tokens)
            response = self.transport.chat_completion(**request_args)
            action = _gui_action(response)
            emit({"type": "model_action", "step": step, "action": action})
            executed = self._execute(action, last_nodes)
            actions.append({"step": step, **action, "result": executed})
            emit({"type": "action_result", "step": step, "result": executed})
            if action["name"] == "gui_finish" and verifier(last_nodes):
                return GuiRunResult(True, step, tuple(actions), last_nodes)
            time.sleep(0.8)
        hierarchy = self._get("/ui_dump")
        if hierarchy.get("ok"):
            last_nodes = _visible_nodes(str(hierarchy.get("content", "")))
        ok = verifier(last_nodes)
        return GuiRunResult(ok, max_steps, tuple(actions), last_nodes, None if ok else "step_budget_exhausted")

    def _execute(self, action: Mapping[str, Any], nodes: tuple[Mapping[str, Any], ...]) -> Mapping[str, Any]:
        name = action["name"]
        arguments = dict(action.get("arguments") or {})
        if name == "gui_finish":
            return {"ok": True, "verified": False, "note": "finish is advisory until verifier passes"}
        if name == "gui_back":
            return self._get("/keyevent", {"key": "KEYCODE_BACK"})
        if name == "gui_scroll":
            direction = str(arguments.get("direction", "down"))
            if direction == "down":
                return self._get("/swipe", {"x1": 540, "y1": 1900, "x2": 540, "y2": 700, "duration": 350})
            if direction == "up":
                return self._get("/swipe", {"x1": 540, "y1": 700, "x2": 540, "y2": 1900, "duration": 350})
            return {"ok": False, "error": "invalid_scroll_direction"}
        if name == "gui_tap_visible_text":
            target = str(arguments.get("text", "")).strip()
            node = _match_node(nodes, target)
            if node is None:
                return {"ok": False, "error": "visible_text_not_found", "text": target}
            x1, y1, x2, y2 = node["bounds"]
            result = self._get("/tap", {"x": (x1 + x2) // 2, "y": (y1 + y2) // 2})
            return result | {"matched_text": node["text"], "bounds": node["bounds"]}
        return {"ok": False, "error": f"unsupported_gui_action:{name}"}

    def _get(self, path: str, params: Mapping[str, Any] | None = None) -> dict[str, Any]:
        url = self.proxy_url + path
        if params:
            url += "?" + parse.urlencode(params)
        with request.urlopen(url, timeout=30) as response:
            payload = json.loads(response.read().decode("utf-8"))
        if not isinstance(payload, dict):
            raise RuntimeError("GUI proxy returned a non-object response")
        return payload


def _gui_messages(
    goal: str,
    nodes: tuple[Mapping[str, Any], ...],
    actions: list[Mapping[str, Any]],
    screenshot_b64: str,
) -> list[dict[str, Any]]:
    system = (
        "You control one bounded Android GUI subtask. Use exactly one supplied function. "
        "Tap only text listed in visible_nodes. If the target is absent, scroll down or up to reveal more settings. "
        "gui_finish is advisory and will be rejected unless a deterministic verifier passes. "
        "Do not type, use shell, change unrelated settings, or claim success from the screenshot alone."
    )
    state = {
        "goal": goal,
        "visible_nodes": [{"text": node["text"], "bounds": node["bounds"]} for node in nodes],
        "prior_actions": actions[-4:],
    }
    return [
        {"role": "system", "content": system},
        {"role": "user", "content": [
            {"type": "text", "text": json.dumps(state, ensure_ascii=False)},
            {"type": "image_url", "image_url": {"url": f"data:image/png;base64,{screenshot_b64}"}},
        ]},
    ]


def _gui_tools() -> list[dict[str, Any]]:
    return [
        {"type": "function", "function": {
            "name": "gui_tap_visible_text",
            "description": "Tap one currently visible UI node by its exact displayed text.",
            "parameters": {
                "type": "object",
                "properties": {"text": {"type": "string"}},
                "required": ["text"],
                "additionalProperties": False,
            },
        }},
        {"type": "function", "function": {
            "name": "gui_back",
            "description": "Press Android Back once.",
            "parameters": {"type": "object", "properties": {}, "additionalProperties": False},
        }},
        {"type": "function", "function": {
            "name": "gui_scroll",
            "description": "Scroll the current Settings list to reveal more items.",
            "parameters": {
                "type": "object",
                "properties": {"direction": {"type": "string", "enum": ["down", "up"]}},
                "required": ["direction"],
                "additionalProperties": False,
            },
        }},
        {"type": "function", "function": {
            "name": "gui_finish",
            "description": "Request completion; the host verifier remains authoritative.",
            "parameters": {
                "type": "object",
                "properties": {"summary": {"type": "string"}},
                "required": ["summary"],
                "additionalProperties": False,
            },
        }},
    ]


def _gui_action(response: Any) -> dict[str, Any]:
    payload = getattr(response, "response_payload", response)
    try:
        message = payload["choices"][0]["message"]
        calls = message.get("tool_calls") or []
        raw = calls[0]
        name = str(raw["function"]["name"])
        encoded = raw["function"].get("arguments") or "{}"
        arguments = json.loads(encoded) if isinstance(encoded, str) else dict(encoded)
    except (KeyError, IndexError, TypeError, ValueError) as exc:
        raise PhoneHarnessCompatibilityError("GUI model returned no valid tool call") from exc
    if name not in {"gui_tap_visible_text", "gui_back", "gui_scroll", "gui_finish"}:
        raise PhoneHarnessCompatibilityError(f"GUI model selected forbidden action: {name}")
    return {"call_id": str(raw.get("id") or f"gui_{uuid.uuid4().hex}"), "name": name, "arguments": arguments}


def _visible_nodes(xml: str) -> tuple[Mapping[str, Any], ...]:
    try:
        root = ET.fromstring(xml)
    except ET.ParseError:
        return ()
    nodes: list[Mapping[str, Any]] = []
    for node in root.iter("node"):
        text = (node.attrib.get("text") or node.attrib.get("content-desc") or "").strip()
        bounds = _parse_bounds(node.attrib.get("bounds", ""))
        if text and bounds is not None and node.attrib.get("visible-to-user", "true") != "false":
            nodes.append({"text": text, "bounds": bounds})
    return tuple(nodes)


def _parse_bounds(raw: str) -> tuple[int, int, int, int] | None:
    match = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", raw)
    if not match:
        return None
    return tuple(int(value) for value in match.groups())  # type: ignore[return-value]


def _match_node(nodes: tuple[Mapping[str, Any], ...], target: str) -> Mapping[str, Any] | None:
    normalized = target.casefold().strip()
    exact = [node for node in nodes if str(node["text"]).casefold().strip() == normalized]
    if exact:
        return exact[0]
    partial = [node for node in nodes if normalized and normalized in str(node["text"]).casefold()]
    return partial[0] if partial else None
