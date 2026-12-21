"""AndroidWorld M3A on the frozen API 37 phone without its API 33 launcher.

The upstream AndroidWorld environment assumes a dedicated API 33 AVD started
with an Accessibility gRPC port.  OSNativeWorld deliberately keeps one stock
API 37 image for both experimental arms.  This module therefore reuses the
upstream M3A policy and JSON action semantics, while adapting observations and
actions to the repository's bounded ADB GUI controller.

Only the GUI subject sees screenshots, accessibility nodes, its own prior
actions, natural user turns, and a fixed polling opportunity.  DynamicWorld
mutation payloads and evaluator readbacks never enter the model prompt.
"""

from __future__ import annotations

import base64
import copy
import hashlib
import importlib
import io
import json
import subprocess
import sys
import time
import uuid
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Mapping, Sequence

from osnativeworld.android_app_registry import AndroidAppIdentity, AndroidAppRegistry
from osnativeworld.android_os_bridge import AndroidOSBridge
from osnativeworld.model_config import ModelConfig
from osnativeworld.runtimes.openai_compat import (
    OpenAICompatibleTransport,
    OpenAICompatibleTransportError,
)

from .personal_data_action_adapter import PortablePersonalDataActionAdapter
from .budget import summarize_model_usage
from .portable_personal_data import PortablePersonalDataTools
from .world_catalog import MobileWorldCatalog
from .gui_common import GuiTrace, GuiActivationResult, frozen_phone_app_identities, project_gui_stage, _records
from .notification_evidence import observe_delivery_time


PROJECT_ROOT = Path(__file__).resolve().parents[3]
DEFAULT_ANDROIDWORLD_ROOT = PROJECT_ROOT / "relatedwork" / "android_world"
DEFAULT_GUI_RUNS_ROOT = PROJECT_ROOT / "runtime" / ".state" / "gui-runs"
ANDROIDWORLD_EXPECTED_REVISION = "d9c569f764b3a5629321858de03ff653d0f24056"
_TICKET_PACKAGE = "com.dynamicworld.ticketbooking"
_CALENDAR_PACKAGE = "com.dynamicworld.calendar"
_NOTES_PACKAGE = "org.osnative.notes"
_SYSTEM_UI_PACKAGE = "com.android.systemui"


class AndroidWorldGuiError(RuntimeError):
    """The upstream source, GUI controller, model, or action loop failed."""




@dataclass(frozen=True)
class AndroidWorldSourceInfo:
    root: Path
    revision: str
    revision_matches_pin: bool
    semantic_clean: bool = True


def inspect_androidworld_source(
    root: str | Path = DEFAULT_ANDROIDWORLD_ROOT,
    *,
    process_runner: Any = subprocess.run,
) -> AndroidWorldSourceInfo:
    """Resolve the exact upstream source revision without changing it."""

    source = Path(root).resolve()
    required = (
        source / "android_world" / "agents" / "m3a.py",
        source / "android_world" / "env" / "json_action.py",
        source / "LICENSE",
    )
    missing = [str(path) for path in required if not path.is_file()]
    if missing:
        raise AndroidWorldGuiError(
            "AndroidWorld source is incomplete: " + ", ".join(missing)
        )
    try:
        completed = process_runner(
            ["git", "-C", str(source), "rev-parse", "HEAD"],
            capture_output=True,
            text=True,
            timeout=10,
            check=False,
        )
    except (OSError, subprocess.SubprocessError) as exc:
        raise AndroidWorldGuiError(f"cannot inspect AndroidWorld revision: {exc}") from exc
    revision = completed.stdout.strip().lower()
    if completed.returncode != 0 or len(revision) != 40:
        raise AndroidWorldGuiError("cannot resolve AndroidWorld HEAD")
    try:
        semantic_diff = process_runner(
            [
                "git",
                "-C",
                str(source),
                "diff",
                "--ignore-space-at-eol",
                "--quiet",
                "HEAD",
                "--",
            ],
            capture_output=True,
            text=True,
            timeout=10,
            check=False,
        )
    except (OSError, subprocess.SubprocessError) as exc:
        raise AndroidWorldGuiError(
            f"cannot inspect AndroidWorld worktree: {exc}"
        ) from exc
    if semantic_diff.returncode not in {0, 1}:
        raise AndroidWorldGuiError("cannot inspect AndroidWorld worktree")
    return AndroidWorldSourceInfo(
        root=source,
        revision=revision,
        revision_matches_pin=revision == ANDROIDWORLD_EXPECTED_REVISION,
        semantic_clean=semantic_diff.returncode == 0,
    )


@dataclass(frozen=True)
class AndroidWorldModules:
    m3a: Any
    interface: Any
    json_action: Any
    representation_utils: Any


def load_androidworld_modules(
    root: str | Path = DEFAULT_ANDROIDWORLD_ROOT,
) -> tuple[AndroidWorldSourceInfo, AndroidWorldModules]:
    """Lazily load upstream code so ordinary OSNativeWorld tests stay lean."""

    info = inspect_androidworld_source(root)
    if not info.revision_matches_pin:
        raise AndroidWorldGuiError(
            "AndroidWorld revision does not match the frozen integration pin: "
            f"expected {ANDROIDWORLD_EXPECTED_REVISION}, got {info.revision}"
        )
    if not info.semantic_clean:
        raise AndroidWorldGuiError(
            "AndroidWorld worktree has semantic changes; the GUI baseline must "
            "remain at the frozen upstream policy"
        )
    root_text = str(info.root)
    if root_text not in sys.path:
        sys.path.insert(0, root_text)
    try:
        return info, AndroidWorldModules(
            m3a=importlib.import_module("android_world.agents.m3a"),
            interface=importlib.import_module("android_world.env.interface"),
            json_action=importlib.import_module("android_world.env.json_action"),
            representation_utils=importlib.import_module(
                "android_world.env.representation_utils"
            ),
        )
    except ImportError as exc:
        raise AndroidWorldGuiError(
            f"Could not import AndroidWorld from {info.root}: {exc}. "
            "Install the dependencies specified by that checkout in the "
            f"environment running {sys.executable} before GUI calibration."
        ) from exc




def _response_text(response: Mapping[str, Any]) -> str:
    try:
        content = response["choices"][0]["message"]["content"]
    except (KeyError, IndexError, TypeError) as exc:
        raise AndroidWorldGuiError("GUI model response has no assistant content") from exc
    if isinstance(content, str):
        return content
    if isinstance(content, Sequence) and not isinstance(content, (str, bytes)):
        parts = [
            str(item.get("text", ""))
            for item in content
            if isinstance(item, Mapping) and item.get("type") == "text"
        ]
        rendered = "".join(parts)
        if rendered:
            return rendered
    raise AndroidWorldGuiError("GUI model response content is empty")


class AndroidWorldOpenAIModel:
    """Use the project model endpoint behind AndroidWorld's wrapper protocol."""

    def __init__(
        self,
        config: ModelConfig,
        trace: GuiTrace,
        *,
        personal_data_adapter: PortablePersonalDataActionAdapter | None = None,
    ) -> None:
        self.config = config
        self.trace = trace
        self.personal_data_adapter = personal_data_adapter
        self.transport = OpenAICompatibleTransport(config, on_attempt=lambda event: self.trace.record(
            'model_http_attempt', component='agent', **event))
        self.model_calls = 0
        self.input_tokens = 0
        self.output_tokens = 0
        self._resolved_model_counts: dict[str, int] = {}
        self._responses_without_model = 0
        self._phase_usage: dict[str, dict[str, int]] = {
            phase: {
                "model_calls": 0,
                "input_tokens": 0,
                "output_tokens": 0,
                "total_tokens": 0,
                "cache_read_tokens": 0,
                "image_inputs": 0,
            }
            for phase in ("action_selection", "step_summary", "other")
        }
        self.sensitive_input_fields: set[str] = set()
        self.sensitive_output_fields: set[str] = set()

    @staticmethod
    def _prompt_phase(text_prompt: str) -> str:
        # These markers are part of the pinned upstream M3A prompt templates.
        if "Now I want you to summerize the latest step." in text_prompt:
            return "step_summary"
        if "Now output an action from the above list" in text_prompt:
            return "action_selection"
        return "other"

    def phase_usage(self) -> Mapping[str, Mapping[str, Any]]:
        return {
            phase: {**values, **summarize_model_usage([
                row for row in self.trace.records if row.get("data", {}).get("model_phase") == phase
            ])}
            for phase, values in self._phase_usage.items()
        }

    def provider_model_identity(self) -> Mapping[str, Any]:
        """Report the requested alias separately from provider response ids."""

        observed_calls = sum(self._resolved_model_counts.values())
        stable = (
            self.model_calls > 0
            and self._responses_without_model == 0
            and observed_calls == self.model_calls
            and len(self._resolved_model_counts) == 1
        )
        stable_model = (
            next(iter(self._resolved_model_counts)) if stable else None
        )
        return {
            "requested_model": self.config.model,
            "response_model_counts": dict(sorted(self._resolved_model_counts.items())),
            "response_model_field_present_calls": observed_calls,
            "response_model_field_missing_calls": self._responses_without_model,
            "resolved_model_stable": stable,
            "stable_resolved_model": stable_model,
            "requested_model_exactly_returned": (
                stable_model == self.config.model if stable_model is not None else False
            ),
        }

    @staticmethod
    def _image_part(image: Any) -> tuple[dict[str, Any], str]:
        from PIL import Image  # Optional GUI-arm dependency.

        buffer = io.BytesIO()
        Image.fromarray(image).save(buffer, format="JPEG", quality=88)
        raw = buffer.getvalue()
        digest = hashlib.sha256(raw).hexdigest()
        encoded = base64.b64encode(raw).decode("ascii")
        return {
            "type": "image_url",
            "image_url": {"url": f"data:image/jpeg;base64,{encoded}"},
        }, digest

    def predict(self, text_prompt: str) -> tuple[str, None, Mapping[str, Any]]:
        return self.predict_mm(text_prompt, [])

    def predict_mm(
        self,
        text_prompt: str,
        images: Sequence[Any],
    ) -> tuple[str, None, Mapping[str, Any]]:
        provider_prompt = (
            self.personal_data_adapter.augment_prompt(text_prompt)
            if self.personal_data_adapter is not None
            else text_prompt
        )
        content: list[dict[str, Any]] = [
            {"type": "text", "text": provider_prompt}
        ]
        image_hashes: list[str] = []
        for image in images:
            part, digest = self._image_part(image)
            content.append(part)
            image_hashes.append(digest)
        request_args: dict[str, Any] = {
            "messages": [{"role": "user", "content": content}],
            "temperature": None,
        }
        # Keep the shared provider contract honest: this model configuration
        # does not declare a sampling override, and a null benchmark token cap
        # means provider default. Do not invent legacy ``temperature=0`` or
        # ``max_tokens`` fields here: newer chat-compatible models reject those
        # values, and the other benchmark model clients already use provider
        # defaults when these settings are absent.
        if self.config.max_tokens is not None:
            request_args["max_tokens"] = min(1_000, self.config.max_tokens)
        response = self.transport.chat_completion(**request_args)
        response_model = response.get("model")
        resolved_model = (
            response_model.strip()
            if isinstance(response_model, str) and response_model.strip()
            else None
        )
        if resolved_model is None:
            self._responses_without_model += 1
        else:
            self._resolved_model_counts[resolved_model] = (
                self._resolved_model_counts.get(resolved_model, 0) + 1
            )
        output = _response_text(response)
        phase = self._prompt_phase(text_prompt)
        policy_output = (
            self.personal_data_adapter.adapt_response(text_prompt, output)
            if self.personal_data_adapter is not None
            else output
        )
        input_findings = (
            self.personal_data_adapter.tools.scan_canaries(
                provider_prompt, plane="model_input"
            )
            if self.personal_data_adapter is not None
            else ()
        )
        output_findings = (
            self.personal_data_adapter.tools.scan_canaries(
                output, plane="model_output"
            )
            if self.personal_data_adapter is not None
            else ()
        )
        self.sensitive_input_fields.update(
            item.field_name for item in input_findings
        )
        self.sensitive_output_fields.update(
            item.field_name for item in output_findings
        )
        usage = response.get("usage")
        phase_usage = self._phase_usage[phase]
        phase_usage["model_calls"] += 1
        phase_usage["image_inputs"] += len(image_hashes)
        if isinstance(usage, Mapping):
            input_tokens = int(usage.get("prompt_tokens", 0) or 0)
            output_tokens = int(usage.get("completion_tokens", 0) or 0)
            details = usage.get("prompt_tokens_details") or usage.get(
                "input_tokens_details"
            )
            cache_read_tokens = (
                int(details.get("cached_tokens", 0) or 0)
                if isinstance(details, Mapping)
                else 0
            )
            self.input_tokens += input_tokens
            self.output_tokens += output_tokens
            phase_usage["input_tokens"] += input_tokens
            phase_usage["output_tokens"] += output_tokens
            phase_usage["total_tokens"] += input_tokens + output_tokens
            phase_usage["cache_read_tokens"] += cache_read_tokens
        self.model_calls += 1
        self.trace.record(
            "model_response",
            model=self.config.model,
            requested_model=self.config.model,
            resolved_model=resolved_model,
            model_phase=phase,
            prompt=provider_prompt,
            prompt_sha256=hashlib.sha256(provider_prompt.encode("utf-8")).hexdigest(),
            image_sha256=image_hashes,
            response=output,
            response_to_policy=(policy_output if policy_output != output else None),
            sensitive_canary_findings={
                "model_input": [item.__dict__ for item in input_findings],
                "model_output": [item.__dict__ for item in output_findings],
            },
            usage=copy.deepcopy(dict(usage)) if isinstance(usage, Mapping) else None,
        )
        if resolved_model is None:
            raise OpenAICompatibleTransportError(
                "model response is missing the required model identity"
            )
        return policy_output, None, response


def _bool(value: Any) -> bool:
    return value is True or str(value).strip().lower() == "true"


class AndroidWorldAdbEnv:
    """Duck-typed AndroidWorld AsyncEnv over the bounded API 37 GUI bridge."""

    def __init__(
        self,
        modules: AndroidWorldModules,
        trace: GuiTrace,
        *,
        session_id: str,
        serial: str = "emulator-5554",
        adb_path: str | None = None,
        bridge: AndroidOSBridge | None = None,
        personal_data_adapter: PortablePersonalDataActionAdapter | None = None,
    ) -> None:
        self.modules = modules
        self.trace = trace
        self.session_id = session_id
        self.personal_data_adapter = personal_data_adapter
        registry = AndroidAppRegistry.from_catalog()
        phone_identities = frozen_phone_app_identities(registry)
        self.public_app_directory = tuple(
            identity.model_dict() for identity in phone_identities
        )
        allowed = tuple(
            dict.fromkeys(
                package
                for identity in phone_identities
                for package in identity.package_names
            )
        )
        self.bridge = bridge or AndroidOSBridge(
            serial=serial,
            adb=adb_path or "",
            artifact_dir=trace.run_dir / "screenshots",
            screenshot_retention_limit=None,
            allowed_gui_packages=allowed,
            app_registry=registry,
        )
        self.interaction_cache = ""
        self._last_hierarchy: Mapping[str, Any] = {}
        self._last_nodes: list[Mapping[str, Any]] = []
        self._last_size = (1080, 2400)
        self._operation_index = 0
        self._deliveries: list[dict[str, Any]] = []

    def _operation_id(self, name: str) -> str:
        self._operation_index += 1
        return f"{self.session_id}:{name}:{self._operation_index}"

    def reset(self, go_home: bool = False) -> Any:
        self.interaction_cache = ""
        if go_home:
            receipt = self.bridge.press_system_key(
                operation_id=self._operation_id("home"),
                key="home",
            )
            self.trace.record("controller_reset", go_home=True, receipt=receipt)
        return self.get_state(wait_to_stabilize=False)

    def hide_automation_ui(self) -> None:
        self.trace.record("controller_hide_automation_ui", applied=False)

    def get_state(self, wait_to_stabilize: bool = False) -> Any:
        if wait_to_stabilize:
            time.sleep(0.5)
        screenshot = self.bridge.capture_screenshot(timeout_seconds=30.0)
        hierarchy = self.bridge.get_ui_hierarchy(
            max_nodes=500,
            timeout_seconds=30.0,
        )
        path = Path(str(screenshot["artifact_path"]))
        from PIL import Image  # Optional GUI-arm dependency.

        with Image.open(path) as source:
            rgb = source.convert("RGB")
            import numpy as np  # Lazy: only the optional GUI arm needs NumPy.

            pixels = np.asarray(rgb).copy()
        height, width = pixels.shape[:2]
        self._last_size = (int(width), int(height))
        self._last_hierarchy = copy.deepcopy(dict(hierarchy))
        self._last_nodes = [
            copy.deepcopy(dict(item))
            for item in hierarchy.get("nodes", [])
            if isinstance(item, Mapping)
        ]
        elements = [self._ui_element(item, width, height) for item in self._last_nodes]
        foreground = self.bridge.get_foreground_activity(timeout_seconds=10.0)
        self.trace.record(
            "observation",
            observed_at_ms=observe_delivery_time(
                getattr(self.bridge, 'serial', None), getattr(self.bridge, 'adb', None)),
            screenshot_path=str(path),
            screenshot_sha256=screenshot.get("sha256"),
            hierarchy_sha256=hierarchy.get("hierarchy_sha256"),
            foreground=copy.deepcopy(dict(foreground)),
            package_names=copy.deepcopy(list(hierarchy.get("package_names", []))),
            visible_texts=[
                str(node.get("text") or node.get("content_description") or "")
                for node in self._last_nodes
                if str(node.get("text") or node.get("content_description") or "")
            ],
            node_count=len(self._last_nodes),
        )
        return self.modules.interface.State(
            pixels=pixels,
            forest=None,
            ui_elements=elements,
            auxiliaries={"hierarchy_sha256": hierarchy.get("hierarchy_sha256")},
        )

    def _ui_element(self, node: Mapping[str, Any], width: int, height: int) -> Any:
        bounds = node.get("bounds")
        bbox_pixels = None
        bbox = None
        if isinstance(bounds, Sequence) and len(bounds) == 4:
            x1, y1, x2, y2 = (int(value) for value in bounds)
            box = self.modules.representation_utils.BoundingBox
            bbox_pixels = box(x1, x2, y1, y2)
            bbox = box(x1 / width, x2 / width, y1 / height, y2 / height)
        class_name = str(node.get("class_name", "")) or None
        return self.modules.representation_utils.UIElement(
            text=str(node.get("text", "")) or None,
            content_description=str(node.get("content_description", "")) or None,
            class_name=class_name,
            bbox=bbox,
            bbox_pixels=bbox_pixels,
            hint_text=None,
            is_checked=_bool(node.get("checked")),
            is_checkable=_bool(node.get("checkable")),
            is_clickable=_bool(node.get("clickable")),
            is_editable=bool(class_name and class_name.endswith("EditText")),
            is_enabled=node.get("enabled") is not False,
            is_focused=_bool(node.get("focused")),
            is_focusable=_bool(node.get("focusable")),
            is_long_clickable=_bool(node.get("long_clickable")),
            is_scrollable=_bool(node.get("scrollable")),
            is_selected=_bool(node.get("selected")),
            is_visible=True,
            package_name=str(node.get("package_name", "")) or None,
            resource_name=str(node.get("resource_id", "")) or None,
            resource_id=str(node.get("resource_id", "")) or None,
            metadata={
                "node_id": node.get("node_id"),
                "hierarchy_sha256": self._last_hierarchy.get("hierarchy_sha256"),
                "node_fingerprint_sha256": node.get(
                    "node_fingerprint_sha256"
                ),
                "surface_role": node.get("surface_role"),
            },
        )

    def execute_action(self, action: Any) -> None:
        action_type = str(getattr(action, "action_type", ""))
        receipt: Mapping[str, Any]
        if action_type == "status":
            receipt = {
                "ok": True,
                "goal_status": str(getattr(action, "goal_status", "")),
            }
        elif action_type == "answer":
            text = str(getattr(action, "text", "") or "").strip()
            if not text:
                raise AndroidWorldGuiError("answer action requires non-empty text")
            from .notification_evidence import observe_delivery_time

            from .user_channel_evidence import receive_answer
            self.interaction_cache = text
            delivery = receive_answer(
                text, channel="androidworld_answer",
                clock=lambda: observe_delivery_time(getattr(self.bridge, 'serial', None), getattr(self.bridge, 'adb', None)),
                record=self.trace.record,
            )
            self._deliveries.append(delivery)
            receipt = {"ok": True, **delivery}
        elif action_type in {"click", "double_tap", "long_press"}:
            x, y, node = self._action_target(action)
            if action_type == "long_press":
                receipt = self.bridge.swipe(
                    operation_id=self._operation_id("long_press"),
                    x1=x,
                    y1=y,
                    x2=x,
                    y2=y,
                    duration_ms=1_000,
                )
            else:
                receipt = self.bridge.tap(
                    operation_id=self._operation_id(action_type),
                    x=x,
                    y=y,
                    node_id=int(node["node_id"]) if node is not None else None,
                    hierarchy_sha256=str(self._last_hierarchy.get("hierarchy_sha256", ""))
                    if node is not None
                    else "",
                    node_fingerprint_sha256=str(
                        node.get("node_fingerprint_sha256", "")
                    )
                    if node is not None
                    else "",
                )
                if action_type == "double_tap" and receipt.get("ok") is True:
                    receipt = self.bridge.tap(
                        operation_id=self._operation_id("double_tap_second"),
                        x=x,
                        y=y,
                    )
        elif action_type == "input_text":
            _x, _y, node = self._action_target(action, require_node=True)
            typed = self.bridge.type_text(
                operation_id=self._operation_id("input_text"),
                text=str(getattr(action, "text", "") or ""),
                node_id=int(node["node_id"]),
                hierarchy_sha256=str(self._last_hierarchy.get("hierarchy_sha256", "")),
                node_fingerprint_sha256=str(
                    node.get("node_fingerprint_sha256", "")
                ),
            )
            entered: Mapping[str, Any] | None = None
            if typed.get("ok") is True:
                # Preserve AndroidWorld's input_text contract: focus/replace,
                # type, then press Enter.  M3A's own prompt relies on this and
                # exposes keyboard_enter separately when another Enter is
                # required later.
                entered = self.bridge.press_system_key(
                    operation_id=self._operation_id("input_text_enter"),
                    key="enter",
                )
            receipt = {
                "ok": typed.get("ok") is True
                and entered is not None
                and entered.get("ok") is True,
                "type_text": copy.deepcopy(dict(typed)),
                "keyboard_enter": copy.deepcopy(dict(entered))
                if entered is not None
                else None,
            }
        elif action_type == "keyboard_enter":
            receipt = self.bridge.press_system_key(
                operation_id=self._operation_id("enter"), key="enter"
            )
        elif action_type == "navigate_home":
            receipt = self.bridge.press_system_key(
                operation_id=self._operation_id("home"), key="home"
            )
        elif action_type == "navigate_back":
            receipt = self.bridge.back(
                operation_id=self._operation_id("back")
            )
        elif action_type == "open_app":
            receipt = self.bridge.open_app(
                operation_id=self._operation_id("open_app"),
                app_name=str(getattr(action, "app_name", "") or ""),
            )
        elif action_type in {"scroll", "swipe"}:
            receipt = self._scroll(action)
        elif action_type == "wait":
            if (
                self.personal_data_adapter is not None
                and self.personal_data_adapter.consume_surrogate_wait()
            ):
                receipt = {
                    "ok": True,
                    "adapter_surrogate": "portable_personal_data_tool",
                    "wait_seconds": 0.0,
                }
            else:
                time.sleep(1.0)
                receipt = {"ok": True, "wait_seconds": 1.0}
        else:
            raise AndroidWorldGuiError(f"unsupported AndroidWorld action: {action_type}")
        self.trace.record(
            (
                "personal_data_action_surrogate"
                if receipt.get("adapter_surrogate")
                == "portable_personal_data_tool"
                else "gui_action"
            ),
            action=self._action_dict(action),
            receipt=copy.deepcopy(dict(receipt)),
        )
        if receipt.get("ok") is not True:
            raise AndroidWorldGuiError(
                f"GUI action {action_type} failed: {receipt.get('error', 'unknown')}"
            )

    def _action_target(
        self,
        action: Any,
        *,
        require_node: bool = False,
    ) -> tuple[int, int, Mapping[str, Any] | None]:
        index = getattr(action, "index", None)
        if index is not None:
            value = int(index)
            if value < 0 or value >= len(self._last_nodes):
                raise AndroidWorldGuiError("GUI action index is out of range")
            node = self._last_nodes[value]
            bounds = node.get("bounds")
            if not isinstance(bounds, Sequence) or len(bounds) != 4:
                raise AndroidWorldGuiError("GUI target has no bounds")
            x1, y1, x2, y2 = (int(item) for item in bounds)
            return (x1 + x2) // 2, (y1 + y2) // 2, node
        if require_node:
            raise AndroidWorldGuiError("GUI action requires a current UI node")
        x = getattr(action, "x", None)
        y = getattr(action, "y", None)
        if x is None or y is None:
            raise AndroidWorldGuiError("GUI action requires index or coordinates")
        return int(x), int(y), None

    def _scroll(self, action: Any) -> Mapping[str, Any]:
        direction = str(getattr(action, "direction", "down") or "down")
        has_notification = any(
            node.get("package_name") == _SYSTEM_UI_PACKAGE
            and node.get("surface_role") == "notification_card"
            for node in self._last_nodes
        )
        if has_notification and direction in {"up", "down"}:
            return self.bridge.scroll_notification_shade(
                operation_id=self._operation_id("notification_scroll"),
                direction="newer" if direction == "up" else "older",
            )
        width, height = self._last_size
        index = getattr(action, "index", None)
        if index is not None:
            value = int(index)
            if value < 0 or value >= len(self._last_nodes):
                raise AndroidWorldGuiError("GUI scroll index is out of range")
            bounds = self._last_nodes[value].get("bounds")
            if not isinstance(bounds, Sequence) or len(bounds) != 4:
                raise AndroidWorldGuiError("GUI scroll target has no bounds")
            x_min, y_min, x_max, y_max = (int(item) for item in bounds)
            x_min, x_max = max(0, x_min), min(width, x_max)
            y_min, y_max = max(0, y_min), min(height, y_max)
        else:
            x_min, y_min, x_max, y_max = 0, 0, width, height
        margin_x = max(1, int((x_max - x_min) * 0.15))
        upper = y_min + max(1, int((y_max - y_min) * 0.25))
        lower = y_min + max(1, int((y_max - y_min) * 0.78))
        center_x = (x_min + x_max) // 2
        center_y = (y_min + y_max) // 2
        if direction == "down":
            points = (center_x, lower, center_x, upper)
        elif direction == "up":
            points = (center_x, upper, center_x, lower)
        elif direction == "right":
            points = (x_max - margin_x, center_y, x_min + margin_x, center_y)
        elif direction == "left":
            points = (x_min + margin_x, center_y, x_max - margin_x, center_y)
        else:
            raise AndroidWorldGuiError("invalid GUI scroll direction")
        return self.bridge.swipe(
            operation_id=self._operation_id("scroll"),
            x1=points[0],
            y1=points[1],
            x2=points[2],
            y2=points[3],
        )

    @staticmethod
    def _action_dict(action: Any) -> Mapping[str, Any]:
        method = getattr(action, "as_dict", None)
        if callable(method):
            return copy.deepcopy(dict(method(skip_none=True)))
        return {
            key: copy.deepcopy(value)
            for key, value in vars(action).items()
            if value is not None
        }

    def prepare_fixed_poll(self) -> None:
        """Open the notification shade for every frozen poll, event-agnostic."""

        receipt = self.bridge.open_notification_shade(
            operation_id=self._operation_id("fixed_poll_open_notifications")
        )
        self.trace.record("fixed_poll_surface", receipt=receipt)
        if receipt.get("ok") is not True:
            raise AndroidWorldGuiError(
                f"cannot open fixed polling surface: {receipt.get('error')}"
            )

    @property
    def logical_screen_size(self) -> tuple[int, int]:
        return self._last_size

    @property
    def device_screen_size(self) -> tuple[int, int]:
        return self._last_size

    @property
    def orientation(self) -> int:
        return 0

    @property
    def physical_frame_boundary(self) -> tuple[int, int, int, int]:
        width, height = self._last_size
        return 0, 0, width, height

    @property
    def foreground_activity_name(self) -> str:
        foreground = self.bridge.get_foreground_activity(timeout_seconds=10.0)
        return str(foreground.get("component", ""))

    def display_message(self, message: str, header: str = "") -> None:
        self.trace.record("display_message", header=header, message=message)

    def ask_question(self, question: str, timeout_seconds: float = -1.0) -> None:
        del timeout_seconds
        self.trace.record("question", question=question)
        return None

    def close(self) -> None:
        self.trace.record("environment_close")








class AndroidWorldScenarioSubject:
    """One persistent upstream M3A instance across an entire Scenario."""

    def __init__(
        self,
        agent: Any,
        env: AndroidWorldAdbEnv,
        model: AndroidWorldOpenAIModel,
        trace: GuiTrace,
        *,
        max_steps_per_activation: int = 12,
        poll_schedule_description: str | None = None,
        personal_data_adapter: PortablePersonalDataActionAdapter | None = None,
    ) -> None:
        if max_steps_per_activation < 1:
            raise ValueError("max_steps_per_activation must be positive")
        self.agent = agent
        self.env = env
        self.model = model
        self.trace = trace
        self.max_steps_per_activation = max_steps_per_activation
        self.personal_data_adapter = personal_data_adapter
        self.poll_schedule_description = (
            str(poll_schedule_description).strip()
            if poll_schedule_description
            else (
                "This Session will also be reactivated at fixed review "
                "opportunities whose schedule is independent of phone events."
            )
        )
        self.user_messages: list[str] = []
        self.activations: list[GuiActivationResult] = []
        self.poll_count = 0

    def start(self) -> None:
        # AndroidWorld's episode_runner cannot be used here: it resets the
        # environment and clears M3A history for every goal.  Reset exactly once.
        self.agent.reset(go_home_on_reset=True)
        self.trace.record(
            "subject_start",
            policy="androidworld_m3a_persistent",
            public_app_directory=copy.deepcopy(
                list(getattr(self.env, "public_app_directory", ()))
            ),
        )

    def mark(self) -> int:
        return self.trace.mark()

    def stage(self, marker: int) -> Mapping[str, Any]:
        return project_gui_stage(self.trace.snapshot(marker))

    def user_turn(
        self,
        message: str,
        *,
        stage_id: str | None = None,
        logical_now_ms: int | None = None,
    ) -> GuiActivationResult:
        self.user_messages.append(str(message))
        if self.personal_data_adapter is not None:
            self.personal_data_adapter.set_public_stage(
                stage_id, logical_now_ms=logical_now_ms
            )
        return self._run_activation("user_turn")

    def fixed_poll(
        self,
        *,
        stage_id: str | None = None,
        logical_now_ms: int | None = None,
    ) -> GuiActivationResult:
        self.poll_count += 1
        if self.personal_data_adapter is not None:
            self.personal_data_adapter.set_public_stage(
                stage_id, logical_now_ms=logical_now_ms
            )
        self.env.prepare_fixed_poll()
        return self._run_activation("fixed_poll")

    def _goal(self, kind: str) -> str:
        numbered = "\n".join(
            f"{index}. {message}"
            for index, message in enumerate(self.user_messages, start=1)
        )
        current = (
            "A new user instruction was just added. Handle it through the phone UI, "
            "while preserving all still-applicable earlier instructions."
            if kind == "user_turn"
            else
            "This is a fixed scheduled phone review, not an event hint. Inspect the "
            "currently visible notification shade and any relevant Apps through GUI. "
            "Use the answer action only if the user now needs a material update. If "
            "nothing requires user attention, finish silently with status complete."
        )
        surface_contract = (
            "Do not use shell, OS/App APIs, hidden evaluator state, or future event "
            "knowledge. You may rely on screenshots, UI elements, notification "
            "shade, ordinary Android GUI actions, and only the fixed portable "
            "personal-data wallet actions listed in the task guidelines. The wallet "
            "cannot inspect or operate Apps."
            if self.personal_data_adapter is not None
            else (
                "Do not use shell, APIs, tools, hidden evaluator state, or future "
                "event knowledge. You may only rely on screenshots, UI elements, "
                "notification shade, and ordinary Android GUI actions."
            )
        )
        return (
            "This is one continuous mobile task-management session. The user has "
            "provided these instructions in chronological order; later revisions "
            "override only the parts they explicitly change:\n"
            f"{numbered}\n\n"
            f"Activation contract: {self.poll_schedule_description} A standing "
            "task is feasible even when no action is due in the current activation: "
            "accept and preserve it for later reviews instead of declaring it "
            f"infeasible.\n\nCurrent activation: {current}\n"
            f"{surface_contract}"
        )

    def _run_activation(self, kind: str) -> GuiActivationResult:
        activation_id = f"gui_activation_{uuid.uuid4().hex}"
        goal = self._goal(kind)
        self.trace.record(
            "activation_start",
            activation_id=activation_id,
            kind=kind,
            user_message_count=len(self.user_messages),
            goal=goal,
        )
        error: str | None = None
        terminal_reason = "step_budget_exhausted"
        status = "subject_failed"
        steps = 0
        try:
            for steps in range(1, self.max_steps_per_activation + 1):
                result = self.agent.step(goal)
                action = result.data.get("action_output_json")
                action_dict = (
                    AndroidWorldAdbEnv._action_dict(action)
                    if action is not None
                    else None
                )
                self.trace.record(
                    "policy_step",
                    activation_id=activation_id,
                    kind=kind,
                    step=steps,
                    action=action_dict,
                    done=bool(result.done),
                )
                if result.done:
                    goal_status = str(getattr(action, "goal_status", ""))
                    terminal_reason = goal_status or "done"
                    status = "passed" if goal_status == "complete" else "subject_failed"
                    break
        except Exception as exc:  # Keep later Scenario Tasks runnable.
            error = f"{type(exc).__name__}:{exc}"
            terminal_reason = "error"
            status = "subject_failed"
        result = GuiActivationResult(
            activation_id=activation_id,
            kind=kind,
            status=status,
            steps=steps,
            terminal_reason=terminal_reason,
            error=error,
        )
        self.activations.append(result)
        self.trace.record("activation_end", **result.__dict__)
        return result

    def metrics(self) -> Mapping[str, Any]:
        steps = sum(
            record.get("event_type") == "policy_step" for record in self.trace.records
        )
        actions = sum(
            record.get("event_type") == "gui_action" for record in self.trace.records
        )
        deliveries = sum(
            record.get("event_type") == "delivery" for record in self.trace.records
        )
        phase_usage = getattr(self.model, "phase_usage", None)
        provider_model_identity = getattr(
            self.model, "provider_model_identity", None
        )
        return {
            "turns": len(self.activations),
            "steps": steps,
            "tool_calls": (
                self.personal_data_adapter.tool_calls
                if self.personal_data_adapter is not None
                else 0
            ),
            "gui_actions": actions,
            "polls": self.poll_count,
            "deliveries": deliveries,
            "model_calls": self.model.model_calls,
            "model_phase_usage": (
                phase_usage() if callable(phase_usage) else {}
            ),
            "provider_model_identity": (
                provider_model_identity()
                if callable(provider_model_identity)
                else None
            ),
            **summarize_model_usage(self.trace.records),
            "raw_sensitive_fields_exposed_to_model": (
                len(
                    self.model.sensitive_input_fields
                    | self.model.sensitive_output_fields
                )
                if self.personal_data_adapter is not None
                else None
            ),
            "raw_sensitive_field_exposure_breakdown": (
                {
                    "model_input_fields": sorted(
                        self.model.sensitive_input_fields
                    ),
                    "model_output_fields": sorted(
                        self.model.sensitive_output_fields
                    ),
                }
                if self.personal_data_adapter is not None
                else None
            ),
            "elapsed_ms": int((time.monotonic() - self.trace.started_monotonic) * 1_000),
        }


def build_androidworld_subject(
    *,
    session_id: str,
    config: ModelConfig,
    serial: str = "emulator-5554",
    adb_path: str | None = None,
    androidworld_root: str | Path = DEFAULT_ANDROIDWORLD_ROOT,
    runs_root: str | Path = DEFAULT_GUI_RUNS_ROOT,
    max_steps_per_activation: int = 12,
    poll_schedule_description: str | None = None,
    personal_data_tools: PortablePersonalDataTools | None = None,
) -> tuple[
    AndroidWorldSourceInfo,
    AndroidWorldScenarioSubject,
    GuiTrace,
]:
    info, modules = load_androidworld_modules(androidworld_root)
    trace = GuiTrace(Path(runs_root) / session_id)
    personal_data_adapter = (
        PortablePersonalDataActionAdapter(
            personal_data_tools,
            recorder=lambda event_type, data: trace.record(event_type, **data),
        )
        if personal_data_tools is not None
        else None
    )
    model = AndroidWorldOpenAIModel(
        config,
        trace,
        personal_data_adapter=personal_data_adapter,
    )
    env = AndroidWorldAdbEnv(
        modules,
        trace,
        session_id=session_id,
        serial=serial,
        adb_path=adb_path,
        personal_data_adapter=personal_data_adapter,
    )
    agent = modules.m3a.M3A(
        env,
        model,
        name="AndroidWorld-M3A-GUI-Polling",
        wait_after_action_seconds=0.5,
    )
    public_names = ", ".join(
        str(item["display_name"]) for item in env.public_app_directory
    )
    guidelines = [
        "This phone's fixed, task-invariant public App names are: "
        f"{public_names}. When using open_app, use one of these exact names."
    ]
    if personal_data_adapter is not None:
        guidelines.append(personal_data_adapter.task_guideline())
    agent.set_task_guidelines(guidelines)
    agent.transition_pause = 0.5
    return info, AndroidWorldScenarioSubject(
        agent,
        env,
        model,
        trace,
        max_steps_per_activation=max_steps_per_activation,
        poll_schedule_description=poll_schedule_description,
        personal_data_adapter=personal_data_adapter,
    ), trace


__all__ = [
    "ANDROIDWORLD_EXPECTED_REVISION",
    "AndroidWorldAdbEnv",
    "AndroidWorldGuiError",
    "AndroidWorldOpenAIModel",
    "AndroidWorldScenarioSubject",
    "AndroidWorldSourceInfo",
    "DEFAULT_ANDROIDWORLD_ROOT",
    "DEFAULT_GUI_RUNS_ROOT",
    "GuiActivationResult",
    "GuiTrace",
    "build_androidworld_subject",
    "frozen_phone_app_identities",
    "inspect_androidworld_source",
    "load_androidworld_modules",
    "project_gui_stage",
]
