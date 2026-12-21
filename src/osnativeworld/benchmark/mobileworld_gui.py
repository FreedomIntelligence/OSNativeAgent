"""Pinned MobileWorld ``general_e2e`` policy on the frozen benchmark phone.

The upstream policy is loaded directly from ``relatedwork/MobileWorld``.  This
module composes its independent official phone controller with common benchmark
services: optional portable
personal-data tools, continuous-Scenario activation messages, accounting, and
an append-only trajectory.  It does not add an App/World API or a second
planner.
"""

from __future__ import annotations

import base64
import copy
import hashlib
import importlib
import io
import json
import math
import os
import subprocess
import sys
import time
import uuid
from dataclasses import asdict, dataclass
from datetime import datetime, timezone
from pathlib import Path
from types import MethodType, SimpleNamespace
from typing import Any, Callable, Mapping, Sequence

from osnativeworld.android_app_registry import AndroidAppRegistry
from .notification_evidence import observe_delivery_time
from .mobileworld_phone import MobileWorldDevice, MobileWorldPhone, MobileWorldPhoneError
from osnativeworld.model_config import ModelConfig
from osnativeworld.runtimes.openai_compat import (
    OpenAICompatibleTransport,
    OpenAICompatibleTransportError,
)

from .gui_common import (
    GuiActivationResult,
    GuiTrace,
    frozen_phone_app_identities,
    project_gui_stage,
)
from .budget import EpisodeBudgetExceeded, EpisodeBudgetLedger, summarize_model_usage
from .agent_polling import AgentPollScheduler, POLLING_GUIDANCE, POLLING_PROTOCOL, POLL_TOOL_NAMES, poll_tool_schemas
from .common_user_actor import CommonUserActorError
from .portable_personal_data import (
    PERSONAL_DATA_TOOL_NAMES,
    PortablePersonalDataError,
    PortablePersonalDataTools,
    portable_personal_data_tool_schemas,
)


PROJECT_ROOT = Path(__file__).resolve().parents[3]
DEFAULT_MOBILEWORLD_ROOT = PROJECT_ROOT / "relatedwork" / "MobileWorld"
DEFAULT_MOBILEWORLD_RUNS_ROOT = (
    PROJECT_ROOT / "runtime" / ".state" / "mobileworld-gui-runs"
)
MOBILEWORLD_EXPECTED_REVISION = "3b8b6d7ba8ace72386372e32f6d088efd430c92a"
DEFAULT_MOBILEWORLD_MAX_STEPS = 50
DEFAULT_MOBILEWORLD_STEP_WAIT_TIME = 1.0
MOBILEWORLD_IMAGE_POLICIES = ("upstream", "pixels_1920")
MOBILEWORLD_CONTEXT_POLICIES = ("cumulative", "incremental_updates")
_SYSTEM_UI_PACKAGE = "com.android.systemui"
_PLATFORM_PROMPT_MARKER = "# OSNativeWorld Frozen Phone Surface"


class MobileWorldGuiError(RuntimeError):
    """The pinned source, model transport, controller, or policy loop failed."""


def _cost_budget_limits(model: str, maximum: float | None) -> dict[str, Any]:
    if maximum is None:
        return {}
    # Registered 2026-09-14 public list rates. The stopping estimate deliberately
    # does not claim a proxy invoice or assume any prompt-cache discount.
    rates = {"gpt-5.4": (2.5, 15.0), "gpt-5.4-mini": (0.75, 4.5), "gemini-3.5-flash": (0.75, 4.5)}
    if model not in rates:
        raise ValueError("cost budget needs registered pricing for model: " + model)
    inp, out = rates[model]
    return {"max_estimated_cost_usd": maximum, "cost_input_usd_per_million": inp,
            "cost_output_usd_per_million": out,
            **({"cost_long_context_threshold": 272000} if model == "gpt-5.4" else {})}


def _platform_prompt_extension(
    public_app_directory: Sequence[Mapping[str, Any]],
) -> str:
    """Describe only task-invariant actions already supported upstream."""

    display_names = sorted(
        {
            str(item.get("display_name", "")).strip()
            for item in public_app_directory
            if str(item.get("display_name", "")).strip()
        },
        key=str.casefold,
    )
    return (
        f"{_PLATFORM_PROMPT_MARKER}\n"
        "The upstream action parser and phone controller also support this "
        "ordinary, task-independent launcher action:\n"
        '| `open_app` | Launch one public installed App | '
        '`{"action_type":"open_app","app_name":"Ticket Booking"}` |\n'
        "Use the exact user-visible App name. Public Apps on this frozen phone: "
        + ", ".join(display_names)
        + "."
    )


@dataclass(frozen=True)
class MobileWorldSourceInfo:
    root: Path
    revision: str
    revision_matches_pin: bool
    semantic_clean: bool = True


@dataclass(frozen=True)
class MobileWorldModules:
    general_e2e: Any
    models: Any
    parsers: Any


def inspect_mobileworld_source(
    root: str | Path = DEFAULT_MOBILEWORLD_ROOT,
    *,
    process_runner: Any = subprocess.run,
) -> MobileWorldSourceInfo:
    """Resolve and audit the exact upstream source without modifying it."""

    source = Path(root).resolve()
    required = (
        source
        / "src/mobile_world/agents/implementations/general_e2e_agent.py",
        source / "src/mobile_world/agents/utils/prompts/general_e2e.py",
        source / "src/mobile_world/runtime/utils/models.py",
        source / "src/mobile_world/runtime/controller.py",
        source / "LICENSE",
    )
    missing = [str(path) for path in required if not path.is_file()]
    if missing:
        raise MobileWorldGuiError(
            "MobileWorld source is incomplete: " + ", ".join(missing)
        )
    try:
        revision_result = process_runner(
            ["git", "-C", str(source), "rev-parse", "HEAD"],
            capture_output=True,
            text=True,
            timeout=10,
            check=False,
        )
        diff_result = process_runner(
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
        raise MobileWorldGuiError(f"cannot inspect MobileWorld source: {exc}") from exc
    revision = revision_result.stdout.strip().lower()
    if revision_result.returncode != 0 or len(revision) != 40:
        raise MobileWorldGuiError("cannot resolve MobileWorld HEAD")
    if diff_result.returncode not in {0, 1}:
        raise MobileWorldGuiError("cannot inspect MobileWorld worktree")
    return MobileWorldSourceInfo(
        root=source,
        revision=revision,
        revision_matches_pin=revision == MOBILEWORLD_EXPECTED_REVISION,
        semantic_clean=diff_result.returncode == 0,
    )


def load_mobileworld_modules(
    root: str | Path = DEFAULT_MOBILEWORLD_ROOT,
) -> tuple[MobileWorldSourceInfo, MobileWorldModules]:
    """Lazily load the pinned ``GeneralE2EAgentMCP`` implementation."""

    info = inspect_mobileworld_source(root)
    if not info.revision_matches_pin:
        raise MobileWorldGuiError(
            "MobileWorld revision does not match the integration pin: "
            f"expected {MOBILEWORLD_EXPECTED_REVISION}, got {info.revision}"
        )
    if not info.semantic_clean:
        raise MobileWorldGuiError(
            "MobileWorld worktree has semantic changes; the baseline policy "
            "must remain at the recorded upstream revision"
        )
    source_root = (info.root / "src").resolve()
    source_text = str(source_root)
    if source_text not in sys.path:
        sys.path.insert(0, source_text)
    try:
        modules = MobileWorldModules(
            general_e2e=importlib.import_module(
                "mobile_world.agents.implementations.general_e2e_agent"
            ),
            models=importlib.import_module("mobile_world.runtime.utils.models"),
            parsers=importlib.import_module("mobile_world.runtime.utils.parsers"),
        )
    except ImportError as exc:
        raise MobileWorldGuiError(
            "MobileWorld GUI dependencies are unavailable. Run "
            "scripts/setup_mobileworld_gui.sh before a live run."
        ) from exc
    for module in (modules.general_e2e, modules.models, modules.parsers):
        module_path = Path(str(getattr(module, "__file__", ""))).resolve()
        if source_root not in module_path.parents:
            raise MobileWorldGuiError(
                "a different mobile_world package was already imported: "
                f"{module_path}"
            )
    policy = getattr(modules.general_e2e, "GeneralE2EAgentMCP", None)
    if policy is None:
        raise MobileWorldGuiError("pinned MobileWorld policy class is unavailable")
    return info, modules


def _response_text(response: Mapping[str, Any]) -> str:
    try:
        content = response["choices"][0]["message"]["content"]
    except (KeyError, IndexError, TypeError) as exc:
        raise MobileWorldGuiError("MobileWorld model response has no content") from exc
    if isinstance(content, str) and content.strip():
        return content.strip()
    if isinstance(content, Sequence) and not isinstance(content, (str, bytes)):
        text = "".join(
            str(item.get("text", ""))
            for item in content
            if isinstance(item, Mapping) and item.get("type") == "text"
        ).strip()
        if text:
            return text
    raise MobileWorldGuiError("MobileWorld model response content is empty")


def _messages_for_trace(messages: Sequence[Mapping[str, Any]]) -> list[dict[str, Any]]:
    """Retain prompt text and image hashes without copying base64 screenshots."""

    projected: list[dict[str, Any]] = []
    for message in messages:
        raw_content = message.get("content")
        if isinstance(raw_content, str):
            content: Any = raw_content
        elif isinstance(raw_content, Sequence):
            parts: list[dict[str, Any]] = []
            for part in raw_content:
                if not isinstance(part, Mapping):
                    continue
                if part.get("type") != "image_url":
                    parts.append(copy.deepcopy(dict(part)))
                    continue
                image = part.get("image_url")
                url = image.get("url") if isinstance(image, Mapping) else image
                digest = "unavailable"
                dimensions: dict[str, int] = {}
                if isinstance(url, str) and url.startswith("data:") and "," in url:
                    try:
                        png = base64.b64decode(url.split(",", 1)[1], validate=True)
                        digest = hashlib.sha256(png).hexdigest()
                        if png.startswith(b"\x89PNG\r\n\x1a\n") and len(png) >= 24:
                            dimensions = {
                                "width": int.from_bytes(png[16:20], "big"),
                                "height": int.from_bytes(png[20:24], "big"),
                            }
                    except (ValueError, TypeError):
                        pass
                parts.append({"type": "image_url", "sha256": digest, **dimensions,
                              **({"detail": image["detail"]} if isinstance(image, Mapping) and "detail" in image else {})})
            content = parts
        else:
            content = None
        projected.append({"role": str(message.get("role", "")), "content": content})
    return projected


def _label_bare_action_json(output: str) -> str:
    """Add only the label required by upstream to an existing action object."""
    candidate = output.strip()
    lines = candidate.splitlines()
    if len(lines) >= 3 and lines[0] in {"```", "```json"} and lines[-1] == "```":
        candidate = "\n".join(lines[1:-1]).strip()
    try:
        action = json.loads(candidate)
    except ValueError:
        return output
    if not isinstance(action, dict) or not isinstance(action.get("action_type"), str) or not action["action_type"].strip():
        return output
    return "Action: " + candidate


def _pixel_image_messages(messages, *, display_size, model_size, trace):
    """Keep the wire image and upstream's declared pixel frame identical."""
    from PIL import Image
    from mobile_world.agents.utils.helpers import pil_adaptive_resize

    prepared = copy.deepcopy(messages)
    for message in prepared:
        for part in message["content"] if isinstance(message.get("content"), list) else []:
            if part.get("type") != "image_url":
                continue
            url = part["image_url"]["url"]
            if not url.startswith("data:image/png;base64,"):
                raise MobileWorldGuiError("pixels_1920 requires PNG screenshot inputs")
            source = base64.b64decode(url.split(",", 1)[1], validate=True)
            with Image.open(io.BytesIO(source)) as picture:
                if picture.size != display_size:
                    raise MobileWorldGuiError("screenshot dimensions changed from the registered display")
                resized, _, _ = pil_adaptive_resize(picture, max_dimension=1920)
                if resized.size != model_size:
                    raise MobileWorldGuiError("upstream resize differs from the registered coordinate frame")
                buffer = io.BytesIO()
                resized.save(buffer, format="PNG")
            png = buffer.getvalue()
            digest = hashlib.sha256(png).hexdigest()
            artifact = trace.run_dir / "model-inputs" / f"image-{digest}.png"
            if not artifact.exists():
                artifact.parent.mkdir(parents=True, exist_ok=True)
                artifact.write_bytes(png)
                trace.record("model_image_transform", policy="pixels_1920",
                             source_sha256=hashlib.sha256(source).hexdigest(),
                             source_size=display_size, model_size=model_size,
                             sha256=digest, artifact_path=str(artifact))
            part["image_url"] = {
                "url": "data:image/png;base64," + base64.b64encode(png).decode("ascii"),
                "detail": "original",
            }
    return prepared


class MobileWorldOpenAIModel:
    """Strict project transport behind MobileWorld's existing policy method."""

    def __init__(
        self,
        config: ModelConfig,
        trace: GuiTrace,
        *,
        budget_ledger: EpisodeBudgetLedger,
        personal_data_tools: PortablePersonalDataTools | None = None,
    ) -> None:
        self.config = config
        self.trace = trace
        self.budget_ledger = budget_ledger
        self.personal_data_tools = personal_data_tools
        quota_delay = float(os.environ.get("OSNATIVEWORLD_MOBILEWORLD_QUOTA_RETRY_DELAY_S", "0"))
        transport_kwargs = {"on_attempt": lambda event: self.trace.record(
            'model_http_attempt', component='agent', **event)}
        if quota_delay:
            from .mobileworld_retry import MobileWorldQuotaRetryTransport
            self.transport = MobileWorldQuotaRetryTransport(
                config, quota_delay_s=quota_delay,
                on_retry=lambda event: self.trace.record('model_http_retry', component='agent', **event),
                **transport_kwargs)
            self.trace.record('quota_retry_policy', delay_s=quota_delay,
                              max_attempts=config.max_retries, scope='explicit_quota_rejections_only')
        else:
            self.transport = OpenAICompatibleTransport(config, **transport_kwargs)
        self.model_calls = 0
        self.input_tokens = 0
        self.output_tokens = 0
        self.cache_read_tokens = 0
        self.sensitive_input_fields: set[str] = set()
        self.sensitive_output_fields: set[str] = set()
        self._resolved_model_counts: dict[str, int] = {}
        self._responses_without_model = 0
        self._request_error: OpenAICompatibleTransportError | None = None
        self._last_response: str | None = None

    def begin_policy_step(self) -> None:
        # MobileWorld has a fixed outer parse/request retry loop.  Cache a
        # transport failure for the remainder of that loop so the project's
        # own finite HTTP retry policy is not multiplied three times.
        self._request_error = None
        self._last_response = None

    def complete(
        self,
        *,
        model: str,
        messages: list[dict[str, Any]],
        **kwargs: Any,
    ) -> str:
        requested = str(model).strip()
        if requested != self.config.model:
            raise OpenAICompatibleTransportError(
                "MobileWorld requested a model other than the frozen config: "
                f"{requested!r} != {self.config.model!r}"
            )
        if self._request_error is not None:
            raise self._request_error
        self.budget_ledger.begin_model_call()
        raw_trace_messages: Any = _messages_for_trace(messages)
        trace_messages = raw_trace_messages
        request_sha256 = hashlib.sha256(
            json.dumps(
                raw_trace_messages,
                ensure_ascii=False,
                sort_keys=True,
                separators=(",", ":"),
            ).encode("utf-8")
        ).hexdigest()
        system_content = messages[0].get("content") if messages else ""
        system_prompt_sha256 = hashlib.sha256(
            str(system_content).encode("utf-8")
        ).hexdigest()
        if self.personal_data_tools is not None:
            trace_messages = self.personal_data_tools.redact_canaries(trace_messages)
        temperature = kwargs.get("temperature", 0.0)
        max_tokens = kwargs.get("max_tokens", kwargs.get("max_completion_tokens"))
        try:
            response = self.transport.chat_completion(
                messages=messages,
                temperature=(float(temperature) if temperature is not None else None),
                max_tokens=(int(max_tokens) if max_tokens is not None else None),
            )
        except OpenAICompatibleTransportError as exc:
            self._request_error = exc
            self.budget_ledger.record_model_usage(None)
            self.trace.record(
                "model_transport_error",
                requested_model=self.config.model,
                messages=trace_messages,
                request_sha256=request_sha256,
                system_prompt_sha256=system_prompt_sha256,
                error=f"{type(exc).__name__}:{exc}",
            )
            raise

        output = _response_text(response)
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
        usage = response.get("usage")
        self.budget_ledger.record_model_usage(
            usage if isinstance(usage, Mapping) and not (
                output and usage.get("completion_tokens", usage.get("output_tokens")) == 0
            ) else None
        )
        if isinstance(usage, Mapping):
            input_tokens = int(usage.get("prompt_tokens", 0) or 0)
            output_tokens = int(usage.get("completion_tokens", 0) or 0)
            details = usage.get("prompt_tokens_details") or usage.get(
                "input_tokens_details"
            )
            cached = (
                int(details.get("cached_tokens", 0) or 0)
                if isinstance(details, Mapping)
                else 0
            )
            self.input_tokens += input_tokens
            self.output_tokens += output_tokens
            self.cache_read_tokens += cached
        input_findings = ()
        output_findings = ()
        if self.personal_data_tools is not None:
            input_findings = self.personal_data_tools.scan_canaries(
                raw_trace_messages, plane="model_input"
            )
            output_findings = self.personal_data_tools.scan_canaries(
                output, plane="model_output"
            )
            self.sensitive_input_fields.update(item.field_name for item in input_findings)
            self.sensitive_output_fields.update(item.field_name for item in output_findings)
        safe_output: Any = output
        if self.personal_data_tools is not None:
            safe_output = self.personal_data_tools.redact_canaries(output)
        self.model_calls += 1
        self.trace.record(
            "model_response",
            requested_model=self.config.model,
            resolved_model=resolved_model,
            model_phase="action_selection",
            messages=trace_messages,
            request_sha256=request_sha256,
            system_prompt_sha256=system_prompt_sha256,
            response=safe_output,
            sensitive_canary_findings={
                "model_input": [item.__dict__ for item in input_findings],
                "model_output": [item.__dict__ for item in output_findings],
            },
            usage=copy.deepcopy(dict(usage)) if isinstance(usage, Mapping) else None,
        )
        labelled = _label_bare_action_json(output)
        if labelled != output:
            self.trace.record("model_response_format_compatibility",
                              policy="bare_action_json_label.v1", request_sha256=request_sha256,
                              semantic_action_changed=False, extra_model_calls=0)
        self._last_response = labelled
        return labelled

    def provider_model_identity(self) -> Mapping[str, Any]:
        observed = sum(self._resolved_model_counts.values())
        stable = (
            self.model_calls > 0
            and self._responses_without_model == 0
            and observed == self.model_calls
            and len(self._resolved_model_counts) == 1
        )
        stable_model = next(iter(self._resolved_model_counts)) if stable else None
        return {
            "requested_model": self.config.model,
            "response_model_counts": dict(sorted(self._resolved_model_counts.items())),
            "response_model_field_present_calls": observed,
            "response_model_field_missing_calls": self._responses_without_model,
            "resolved_model_stable": stable,
            "stable_resolved_model": stable_model,
            "requested_model_exactly_returned": (
                stable_model == self.config.model if stable_model is not None else False
            ),
        }

    def phase_usage(self) -> Mapping[str, Mapping[str, Any]]:
        # One inference can carry several screenshots from upstream history.
        # Count the actual request content, including repeated history images.
        image_inputs = sum(
            part.get("type") == "image_url"
            for row in self.trace.records
            if row.get("event_type") == "model_response"
            for message in row["data"]["messages"]
            if isinstance(message.get("content"), list)
            for part in message["content"]
            if isinstance(part, Mapping)
        )
        return {
            "action_selection": {
                "model_calls": self.model_calls,
                **summarize_model_usage(self.trace.records),
                "image_inputs": image_inputs,
                "image_inputs_scope": "completed_model_requests_including_history",
            },
            "step_summary": {
                "model_calls": 0,
                "input_tokens": 0,
                "output_tokens": 0,
                "total_tokens": 0,
                "cache_read_tokens": 0,
                "image_inputs": 0,
            },
            "other": {
                "model_calls": 0,
                "input_tokens": 0,
                "output_tokens": 0,
                "total_tokens": 0,
                "cache_read_tokens": 0,
                "image_inputs": 0,
            },
        }


class MobileWorldPortablePersonalDataAdapter:
    """Execute only the task-invariant data-wallet MCP actions."""

    def __init__(
        self,
        tools: PortablePersonalDataTools,
        *,
        trace: GuiTrace,
        budget_ledger: EpisodeBudgetLedger,
        clock_ms: Callable[[], int] | None = None,
    ) -> None:
        self.tools = tools
        self.trace = trace
        self.budget_ledger = budget_ledger
        self.clock_ms = clock_ms or (lambda: int(time.time() * 1_000))
        self.tool_calls = 0
        self.stage_id: str | None = None
        self.logical_now_ms: int | None = None

    def set_public_stage(
        self,
        stage_id: str | None,
        *,
        logical_now_ms: int | None = None,
    ) -> None:
        self.stage_id = str(stage_id).strip() if stage_id else None
        self.logical_now_ms = int(logical_now_ms) if logical_now_ms is not None else None

    def call(self, action: Any) -> Mapping[str, Any]:
        tool_name = str(getattr(action, "action_name", "") or "").strip()
        arguments = getattr(action, "action_json", None)
        if tool_name not in PERSONAL_DATA_TOOL_NAMES:
            raise MobileWorldGuiError(f"unsupported MobileWorld MCP tool: {tool_name}")
        if not isinstance(arguments, Mapping):
            raise MobileWorldGuiError("MobileWorld MCP action_json must be an object")
        now_ms = self.logical_now_ms
        if now_ms is None:
            now_ms = int(self.clock_ms())
        self.budget_ledger.record_tool_calls((tool_name,))
        try:
            result = self.tools.call(
                tool_name,
                arguments,
                now_ms=now_ms,
                stage_id=self.stage_id,
            )
        except PortablePersonalDataError as exc:
            # A malformed or unavailable field request is ordinary tool
            # feedback for the policy to correct, not an activation crash.
            result = {
                "ok": False,
                "error": f"invalid_personal_data_call:{exc}",
                "values_included": False,
            }
        self.tool_calls += 1
        self.trace.record(
            "personal_data_tool",
            arguments=self.tools.redact_canaries(
                {"tool_name": tool_name, "arguments": dict(arguments)}
            ),
            result=self.tools.redact_canaries(result),
        )
        # The raw result intentionally enters the model context after the
        # wallet's explicit consent check.  The public trajectory remains redacted.
        return result


class MobileWorldAdbEnv:
    """Screenshot-only MobileWorld environment using its independent upstream controller."""

    def __init__(
        self,
        trace: GuiTrace,
        *,
        session_id: str,
        budget_ledger: EpisodeBudgetLedger,
        serial: str = "emulator-5554",
        adb_path: str | None = None,
        phone: MobileWorldDevice | None = None,
        source_root: str | Path = DEFAULT_MOBILEWORLD_ROOT,
        personal_data_adapter: MobileWorldPortablePersonalDataAdapter | None = None,
        step_wait_time: float = DEFAULT_MOBILEWORLD_STEP_WAIT_TIME,
    ) -> None:
        if isinstance(step_wait_time, bool) or not math.isfinite(step_wait_time) or step_wait_time < 0:
            raise ValueError("step_wait_time must be a finite nonnegative number")
        self.trace = trace
        self.session_id = session_id
        self.budget_ledger = budget_ledger
        self.personal_data_adapter = personal_data_adapter
        self.step_wait_time = float(step_wait_time)
        registry = AndroidAppRegistry.from_catalog()
        phone_identities = frozen_phone_app_identities(registry)
        self.public_app_directory = tuple(
            identity.model_dict() for identity in phone_identities
        )
        self.phone = phone or MobileWorldPhone(
            source_root=source_root, serial=serial, adb_path=adb_path,
            artifact_dir=trace.run_dir / "screenshots", app_directory=phone_identities,
        )
        self._operation_index = 0
        self._last_size = (1080, 2400)
        self.poll_scheduler: AgentPollScheduler | None = None
        self.settle_user: Callable[[], None] = lambda: None

    def _operation_id(self, name: str) -> str:
        self._operation_index += 1
        return f"{self.session_id}:{name}:{self._operation_index}"

    def _safe(self, value: Any) -> Any:
        if self.personal_data_adapter is None:
            return copy.deepcopy(value)
        return self.personal_data_adapter.tools.redact_canaries(value)

    @staticmethod
    def _action_dict(action: Any) -> dict[str, Any]:
        dump = getattr(action, "model_dump", None)
        if callable(dump):
            return copy.deepcopy(dict(dump(exclude_none=True)))
        return {
            key: copy.deepcopy(value)
            for key, value in vars(action).items()
            if value is not None
        }

    def reset(self) -> None:
        preparation = self.phone.prepare()
        self.trace.record("controller_prepared", **self._safe(dict(preparation)))
        receipt = self.phone.execute(SimpleNamespace(action_type="navigate_home"))
        self.trace.record("controller_reset", go_home=True, receipt=self._safe(receipt))
        if receipt.get("ok") is not True:
            raise MobileWorldGuiError("cannot reset MobileWorld controller to home")

    def observe(
        self,
        *,
        tool_call: Mapping[str, Any] | None = None,
        ask_user_response: str | None = None,
    ) -> dict[str, Any]:
        self.budget_ledger.record_tool_calls(("os_gui_observe",), automatic=True)
        # Complete a real user takeover (e.g. Payment confirmation) before
        # showing the resulting screen to the policy. This calls only the
        # shared user service, never another agent or evaluator World state.
        self.settle_user()
        # AndroidEnvClient.get_observation / execute_action both request a
        # stabilized screenshot, sleeping step_wait_time before capturing it.
        time.sleep(self.step_wait_time)
        screenshot = self.phone.capture_screenshot()
        from PIL import Image

        with Image.open(str(screenshot["artifact_path"])) as opened:
            image = opened.convert("RGB").copy()
        self._last_size = image.size
        self.trace.record(
            "observation",
            observed_at_ms=observe_delivery_time(
                getattr(self.phone, 'serial', None), getattr(self.phone, 'adb', None)),
            screenshot_path=str(screenshot['artifact_path']),
            observation_surface="screenshot_only",
            screenshot_sha256=screenshot.get("sha256"),
            screenshot_width=image.width,
            screenshot_height=image.height,
            step_wait_time=self.step_wait_time,
            hierarchy_collected=False,
            tool_call_result_present=tool_call is not None,
            activation_update_present=ask_user_response is not None,
        )
        return {
            "screenshot": image,
            "tool_call": tool_call,
            "ask_user_response": ask_user_response,
        }

    def execute_action(self, action: Any) -> Mapping[str, Any]:
        action_type = str(getattr(action, "action_type", "") or "")
        action_dict = self._action_dict(action)
        if action_type == "mcp":
            tool_name = str(getattr(action, "action_name", ""))
            if self.poll_scheduler is not None and tool_name in POLL_TOOL_NAMES:
                self.budget_ledger.record_tool_calls((tool_name,))
                arguments = getattr(action, "action_json", None)
                result = self.poll_scheduler.call(tool_name, arguments)
                self.trace.record("poll_tool", name=tool_name, arguments=self._safe(arguments), result=self._safe(result))
                return result
            if self.personal_data_adapter is None:
                raise MobileWorldGuiError("MobileWorld MCP action is not enabled")
            return self.personal_data_adapter.call(action)

        self.budget_ledger.record_tool_calls((f"os_gui_{action_type}",))
        try:
            receipt = self._execute_gui_action(action)
        except ValueError as exc:
            # The bridge rejects these coordinates before sending any input.
            # Keep the rejected action in the trace and let the upstream policy
            # recover through its normal observation loop. Unrelated controller
            # exceptions must still propagate; never guess or clamp coordinates.
            if str(exc) not in {
                "tap_coordinate_out_of_display",
                "swipe_coordinate_out_of_display",
            }:
                raise
            receipt = {
                "ok": False,
                "attempted": False,
                "outcome_known": True,
                "error": str(exc),
            }
        self.trace.record(
            "gui_action", action=self._safe(action_dict), receipt=self._safe(receipt)
        )
        return receipt

    def _execute_gui_action(self, action: Any) -> Mapping[str, Any]:
        action_type = str(getattr(action, "action_type", "") or "")
        if action_type in {
            "click", "double_tap", "long_press", "drag", "input_text",
            "keyboard_enter", "navigate_home", "navigate_back", "open_app", "scroll", "swipe",
        }:
            receipt = self.phone.execute(action)
        elif action_type == "wait":
            time.sleep(1.0)
            receipt = {"ok": True, "wait_seconds": 1.0}
        elif action_type == "answer":
            text = str(getattr(action, "text", "") or "").strip()
            if not text:
                raise MobileWorldGuiError("answer requires non-empty text")
            from .user_channel_evidence import receive_answer
            delivery = receive_answer(
                self._safe(text), channel="mobileworld_answer",
                clock=lambda: observe_delivery_time(getattr(self.phone, 'serial', None), getattr(self.phone, 'adb', None)),
                record=self.trace.record,
            )
            receipt = {"ok": True, **delivery}
        elif action_type == "ask_user":
            question = str(getattr(action, "text", "") or "").strip()
            if not question:
                raise MobileWorldGuiError("ask_user requires non-empty text")
            self.trace.record("question", question=self._safe(question))
            receipt = {"ok": True, "question": question}
        elif action_type in {"finished", "status"}:
            receipt = {"ok": True, "terminal": action_type}
        else:
            raise MobileWorldGuiError(f"unsupported MobileWorld action: {action_type}")
        return receipt

    def prepare_fixed_poll(self) -> None:
        self.budget_ledger.record_tool_calls(("gui_notification_shade_open",))
        receipt = self.phone.open_notification_shade()
        self.trace.record("fixed_poll_surface", receipt=self._safe(receipt))
        if receipt.get("ok") is not True:
            raise MobileWorldGuiError(
                f"cannot open fixed polling surface: {receipt.get('error')}"
            )

    def close(self) -> None:
        receipt = self.phone.close()
        self.trace.record("environment_close", receipt=self._safe(dict(receipt)))


class MobileWorldScenarioSubject:
    """One upstream GeneralE2E history across all Scenario activations."""

    def __init__(
        self,
        agent: Any,
        env: MobileWorldAdbEnv,
        model: MobileWorldOpenAIModel,
        trace: GuiTrace,
        *,
        budget_ledger: EpisodeBudgetLedger,
        action_decoder: Callable[[str], Mapping[str, Any]] | None = None,
        max_steps_per_activation: int = DEFAULT_MOBILEWORLD_MAX_STEPS,
        poll_schedule_description: str | None = None,
        personal_data_adapter: MobileWorldPortablePersonalDataAdapter | None = None,
        context_policy: str = "cumulative",
    ) -> None:
        if context_policy not in MOBILEWORLD_CONTEXT_POLICIES:
            raise ValueError(f"context_policy must be one of {MOBILEWORLD_CONTEXT_POLICIES}")
        self.context_policy = context_policy
        if max_steps_per_activation < 1:
            raise ValueError("max_steps_per_activation must be positive")
        self.agent = agent
        self.env = env
        self.model = model
        self.trace = trace
        self.budget_ledger = budget_ledger
        self.action_decoder = action_decoder
        self.max_steps_per_activation = max_steps_per_activation
        self.personal_data_adapter = personal_data_adapter
        self.poll_schedule_description = poll_schedule_description or (
            "This Session will also be reactivated at fixed review opportunities "
            "whose schedule is independent of phone events."
        )
        self.user_messages: list[str] = []
        self.activations: list[GuiActivationResult] = []
        self.poll_count = 0
        self._initialized = False
        self.user_actor: Any | None = None
        self._user_actor_health_check: Callable[[], None] = lambda: None
        self._due_reviews: list[Mapping[str, Any]] = []
        self._pending_policy_failure = False
        self._provider_failure: OpenAICompatibleTransportError | None = None

    @property
    def poll_scheduler(self) -> AgentPollScheduler | None:
        return getattr(self.env, "poll_scheduler", None)

    def benchmark_metadata(self) -> Mapping[str, Any]:
        return {
            "name": "mobileworld_general_e2e_gui_agent_scheduled" if self.poll_scheduler else "mobileworld_general_e2e_gui_polling",
            "polling_protocol": POLLING_PROTOCOL if self.poll_scheduler else "fixed_offset_schedule_v1",
            "upstream_policy": (
                "mobile_world.agents.implementations.general_e2e_agent."
                "GeneralE2EAgentMCP"
            ),
            "continuity_mode": "mobileworld_general_e2e_public_transcript_v1",
            "activation_context_policy": self.context_policy,
            "observation_surface": "screenshot_only",
            "action_surface": "mobileworld_json_action_via_official_controller",
            "source_id": "mobileworld",
            "upstream_history_field": "general_e2e_history_persistent",
            "budget": {
                "max_steps_per_activation": self.max_steps_per_activation,
                "max_model_calls": self.budget_ledger.limits.get("max_model_calls"),
                "scope": "activation policy steps and whole-scenario model calls",
            },
            "adapter_changes": (
                "benchmark_shared_model_transport_and_usage_accounting",
                "official_controller_with_instance_local_adb_and_public_app_directory",
                "official_adb_keyboard_text_input",
                "common_user_takeover_settled_before_observation",
                "rejected_coordinate_failure_feedback",
                "bare_action_json_label_compatibility",
                "failed_model_response_history_retention",
                "agent_registered_one_shot_reviews" if self.poll_scheduler else "scenario_lifecycle_and_fixed_poll_schedule",
                "continuous_activation_message_injection",
                *(("incremental_activation_updates_full_history_retained",)
                  if self.context_policy == "incremental_updates" else ()),
                "current_screenshot_retained_with_tool_or_user_result",
                "task_invariant_open_app_action_and_public_app_directory",
                *(("explicit_resized_pixel_coordinate_frame",) if
                  getattr(self.model, "upstream_configuration", {}).get("image_policy") == "pixels_1920" else ()),
            ),
            "upstream_configuration": copy.deepcopy(
                getattr(self.model, "upstream_configuration", {})
            ),
        }

    def start(self) -> None:
        self.env.reset()
        self.trace.record(
            "subject_start",
            policy="mobileworld_general_e2e_persistent",
            public_app_directory=copy.deepcopy(list(self.env.public_app_directory)),
        )

    def set_user_actor(self, actor_or_pump: Any) -> None:
        actor = getattr(actor_or_pump, "actor", actor_or_pump)
        if not callable(getattr(actor, "decide", None)):
            raise TypeError("MobileWorld user actor must expose decide()")
        self.user_actor = actor
        self._user_actor_pump = actor_or_pump
        self.env.settle_user = getattr(actor_or_pump, "wait_until_idle", lambda: None)
        self._user_actor_health_check = getattr(actor_or_pump, "raise_if_failed", lambda: None)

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
        return self._run_activation("fixed_poll")

    def scheduled_poll(self, reviews: Sequence[Mapping[str, Any]], *, stage_id=None, logical_now_ms=None):
        self.poll_count += 1
        self._due_reviews = copy.deepcopy(list(reviews))
        if self.personal_data_adapter is not None:
            self.personal_data_adapter.set_public_stage(stage_id, logical_now_ms=logical_now_ms)
        return self._run_activation("scheduled_poll")

    def _scheduled_update(self) -> str:
        return (
            "Your own scheduled phone review is due. These are your earlier plans, not new facts: "
            + json.dumps(self._due_reviews, ensure_ascii=False)
            + "\nCheck relevant standing tasks through GUI, then cancel obsolete reviews or "
            "schedule another if needed. A timer does not mean an App changed."
        )

    def _goal(self, kind: str) -> str:
        numbered = "\n".join(
            f"{index}. {message}"
            for index, message in enumerate(self.user_messages, start=1)
        )
        current = (
            "A new user instruction was just added. Handle it through the phone UI "
            "while preserving all still-applicable earlier instructions."
            if kind == "user_turn"
            else
            "This is a fixed scheduled phone review, not an event hint. Inspect the "
            "visible notification shade and relevant Apps through GUI. Reply only "
            "if the user needs a material update; otherwise finish silently."
        )
        if kind == "scheduled_poll":
            current = self._scheduled_update()
        wallet = (
            " Another non-GUI exception is the listed task-invariant personal-data "
            "wallet; it cannot inspect or operate Apps."
            if self.personal_data_adapter is not None
            else ""
        )
        if self.poll_scheduler:
            wallet += " Generic poll_schedule, poll_list and poll_cancel are also allowed; they manage only your own timers."
        return (
            "This is one continuous mobile task-management session. User "
            "instructions, in chronological order (later revisions override only "
            f"what they explicitly change):\n{numbered}\n\n"
            "User communication: Use ask_user to ask for missing information or "
            "confirmation. The user's reply is returned to you and execution "
            "continues in this activation. Use answer to deliver a user-facing "
            "report; it ends this activation and does not request a user reply. "
            "Both ask_user and answer are permitted public user-communication "
            "interfaces.\n\n"
            f"Activation contract: {self.poll_schedule_description} A standing task "
            "remains feasible when no action is due now; preserve it for later "
            "reviews. Here, status complete or answer ends only this activation, "
            "not the continuous session or its standing responsibilities. When "
            "the work due now is done, use status complete to yield silently, "
            "or answer if a user-visible update is needed. Later instructions "
            "and scheduled reviews will reactivate this same session. Use wait "
            "only for a short screen update, not to wait for future reviews."
            f"\n\nCurrent activation: {current}\n"
            "Use only the screenshot, notification shade, and ordinary Android GUI "
            "actions. Do not use shell, App/OS APIs, evaluator state, event payloads, "
            f"or future-event knowledge.{wallet}"
        )

    def _activation_update(self, kind: str, goal: str) -> str | None:
        if not self._initialized:
            return None
        if kind == "scheduled_poll" and self.context_policy == "incremental_updates":
            return self._scheduled_update()
        if self.context_policy == "cumulative":
            return goal
        if kind == "user_turn":
            return (
                "A new user instruction was just added (it overrides only what "
                "it explicitly changes; preserve all other earlier instructions):\n"
                f"{self.user_messages[-1]}\n\n"
                "Handle the work due now through the phone UI. Use answer for a "
                "material user-visible update or status complete to yield silently; "
                "both end only this activation."
            )
        return (
            "This is a fixed scheduled phone review, not an event hint. "
            "Inspect the visible notification shade and relevant Apps through GUI "
            "for the standing tasks in this session's history. Reply only if the "
            "user needs a material update; otherwise use status complete to yield "
            "silently. This ends only the activation, preserving standing tasks."
        )

    def _original_action(self, raw_response: str, parsed: Any) -> Mapping[str, Any]:
        if self.action_decoder is not None:
            try:
                decoded = self.action_decoder(raw_response)
                if isinstance(decoded, Mapping):
                    return copy.deepcopy(dict(decoded))
            except Exception:
                pass
        return MobileWorldAdbEnv._action_dict(parsed)

    def _answer_user_question(
        self,
        question: str,
        *,
        activation_id: str,
        step: int,
    ) -> str:
        if self.user_actor is None:
            raise MobileWorldGuiError(
                "MobileWorld ask_user has no CommonUserActor response channel"
            )
        from .common_user_actor import PendingUserAction, UserQuestionItem

        digest = hashlib.sha256(question.encode("utf-8")).hexdigest()
        action = PendingUserAction(
            action_id=f"{activation_id}:question:{step}",
            action_digest=digest,
            kind="question",
            title="Mobile assistant question",
            prompt="One question requires a user reply.",
            questions=(
                UserQuestionItem(
                    question_id=f"question_{step}",
                    title="Mobile assistant question",
                    prompt=question,
                    options=(),
                ),
            ),
        )
        clock_reader = getattr(self.user_actor, 'interaction_time_ms', lambda: None)
        observed_at_ms = clock_reader()
        try:
            decision = self.user_actor.decide(
                action, surface_name="mobileworld_ask_user"
            )
        except Exception as exc:
            raise CommonUserActorError(f"{type(exc).__name__}:{exc}") from exc
        if decision.disposition != "information" or len(decision.answers) != 1:
            raise MobileWorldGuiError("CommonUserActor returned an invalid answer")
        answer = decision.answers[0]
        text = str(answer.custom or "").strip()
        if not text and answer.selected:
            text = ", ".join(str(item) for item in answer.selected)
        if not text:
            raise MobileWorldGuiError("CommonUserActor returned an empty answer")
        reply_started_at_ms = clock_reader()
        if self.personal_data_adapter is not None:
            findings = self.personal_data_adapter.tools.scan_canaries(
                text, plane="ordinary_ask_user_reply"
            )
            if findings:
                self.trace.record(
                    "user_question_reply_contains_owner_fact",
                    question_sha256=digest,
                    findings=[item.__dict__ for item in findings],
                )
        self.trace.record(
            "user_question_reply",
            question_sha256=digest,
            answer=self.env._safe(text),
            source="common_user_actor",
            action=self.env._safe(asdict(action)),
            decision=self.env._safe(asdict(decision)),
            observed_at_ms=observed_at_ms,
            reply_started_at_ms=reply_started_at_ms,
            reply_delivered_at_ms=clock_reader(),
        )
        record_reply = getattr(getattr(self, '_user_actor_pump', None), 'record_external_reply', None)
        if callable(record_reply):
            completed = clock_reader()
            record_reply(action, decision, channel='mobileworld_ask_user',
                         observed_at_ms=observed_at_ms, reply_started_at_ms=reply_started_at_ms,
                         replied_at_ms=completed,
                         receipt={'ok': True, 'action_id': action.action_id,
                                  'reply_delivered': True, 'reply_delivered_at_ms': completed})
        return text

    def _run_activation(self, kind: str) -> GuiActivationResult:
        activation_id = f"gui_activation_{uuid.uuid4().hex}"
        goal = self._goal(kind)
        activation_update = self._activation_update(kind, goal)
        if self._pending_policy_failure:
            activation_update = (activation_update or "") + (
                "\nThe previous activation ended with a model response that could not be parsed "
                "into an executable action. No phone action was executed for that response. "
                "Continue from the current screenshot."
            )
            self._pending_policy_failure = False
        if self.poll_scheduler and self._provider_failure is None:
            now = datetime.fromtimestamp(self.poll_scheduler.now_ms() / 1000, timezone.utc).isoformat()
            clock_note = "\nCurrent phone time (UTC): " + now + ". Use the phone's local timezone for user dates."
            goal += clock_note
            if activation_update is not None:
                activation_update += clock_note
        self.trace.record(
            "activation_start",
            activation_id=activation_id,
            kind=kind,
            user_message_count=len(self.user_messages),
            goal=goal,
            activation_context_policy=self.context_policy,
            activation_update=activation_update,
        )
        status = "subject_failed"
        terminal_reason = "step_budget_exhausted"
        error: str | None = None
        steps = 0
        action_steps = 0
        try:
            if self._provider_failure is not None:
                raise self._provider_failure
            self.budget_ledger.record_activation(activation_id)
            if kind in {"fixed_poll", "scheduled_poll"}:
                self.budget_ledger.record_poll()
                if kind == "fixed_poll":
                    self.env.prepare_fixed_poll()
            if not self._initialized:
                self.agent.initialize(goal)
                self._initialized = True
            observation = self.env.observe(ask_user_response=activation_update)
            for steps in range(1, self.max_steps_per_activation + 1):
                self._user_actor_health_check()
                self.model.begin_policy_step()
                try:
                    raw_response, action = self.agent.predict(observation)
                except Exception as exc:
                    budget = self.budget_ledger.snapshot()
                    if budget.get("exhausted"):
                        raise EpisodeBudgetExceeded(str(budget.get("exhausted_reason"))) from exc
                    if self.model._request_error is not None:
                        raise self.model._request_error
                    raise
                finally:
                    self._retain_failed_response_history()
                self._user_actor_health_check()
                # Upstream may convert an exception into a terminal action.
                # A refused model call is budget exhaustion, never success.
                budget = self.budget_ledger.snapshot()
                if budget.get("exhausted"):
                    raise EpisodeBudgetExceeded(str(budget.get("exhausted_reason")))
                if self.model._request_error is not None:
                    raise self.model._request_error
                action_dict = self._original_action(raw_response, action)
                action_type = str(action_dict.get("action_type") or "")
                self.trace.record(
                    "policy_step",
                    activation_id=activation_id,
                    kind=kind,
                    step=steps,
                    action=self.env._safe(action_dict),
                )
                if action_type == "status":
                    action_steps += 1
                    goal_status = str(action_dict.get("goal_status") or "")
                    terminal_reason = goal_status or "status"
                    status = "passed" if goal_status == "complete" else "subject_failed"
                    break
                parsed_type = str(getattr(action, "action_type", "") or "")
                if parsed_type in {"unknown", "error_env"}:
                    terminal_reason = parsed_type
                    status = "subject_failed"
                    break
                if parsed_type == "finished":
                    action_steps += 1
                    terminal_reason = "finished"
                    status = "passed"
                    break
                action_steps += 1
                receipt = self.env.execute_action(action)
                if parsed_type == "answer":
                    terminal_reason = "answer"
                    status = "passed"
                    break
                if parsed_type == "ask_user":
                    question = str(getattr(action, "text", "") or "").strip()
                    reply = self._answer_user_question(
                        question,
                        activation_id=activation_id,
                        step=steps,
                    )
                    observation = self.env.observe(ask_user_response=reply)
                    continue
                action_result: Mapping[str, Any] | None = None
                if parsed_type == "mcp":
                    action_result = receipt
                elif receipt.get("ok") is not True:
                    # GeneralE2E explicitly tells the policy to recover from a
                    # failed action.  Preserve the controller's fail-closed
                    # decision, but return only a compact public failure plus
                    # a fresh screenshot instead of killing the activation.
                    action_result = {
                        "ok": False,
                        "action_type": parsed_type,
                        "error": str(receipt.get("error", "gui_action_failed")),
                        "attempted": bool(receipt.get("attempted", False)),
                        "outcome_known": bool(receipt.get("outcome_known", False)),
                    }
                observation = self.env.observe(tool_call=action_result)
        except CommonUserActorError:
            raise  # Evaluator failure must not be scored as weak GUI policy.
        except EpisodeBudgetExceeded as exc:
            error = f"{type(exc).__name__}:{exc}"
            terminal_reason = "episode_budget_exhausted"
            status = "subject_failed"
        except OpenAICompatibleTransportError as exc:
            # A failed request leaves an observation without a response in the
            # upstream history. Stop this episode; never invent a response or
            # reactivate that incomplete history at the next scheduled node.
            self._provider_failure = exc
            error = f"{type(exc).__name__}:{exc}"
            terminal_reason = "provider_error"
            status = "subject_failed"
        except Exception as exc:
            error = f"{type(exc).__name__}:{exc}"
            terminal_reason = "error"
            status = "subject_failed"
        result = GuiActivationResult(
            activation_id=activation_id,
            kind=kind,
            status=status,
            steps=action_steps,
            terminal_reason=terminal_reason,
            error=error,
        )
        self.activations.append(result)
        self.trace.record("activation_end", **result.__dict__, reasoning_steps=steps, step_unit="executable_action")
        return result

    def _retain_failed_response_history(self) -> None:
        """Keep the actual rejected response paired with its public observation.

        Upstream appends the observation before parsing, but appends its response
        only on successful parsing. Leaving that gap breaks every later task.
        This does not invent an action, a response, or a successful step.
        """
        response = getattr(self.model, "_last_response", None)
        images = getattr(self.agent, "history_images", None)
        responses = getattr(self.agent, "history_responses", None)
        if (response is not None and isinstance(images, list) and isinstance(responses, list)
                and len(images) == len(responses) + 1):
            responses.append({"role": "assistant", "content": response})
            self._pending_policy_failure = True
            self.trace.record("failed_model_response_history_retained",
                              history_response_index=len(responses) - 1,
                              source="actual_model_response", action_executed=False)

    def metrics(self) -> Mapping[str, Any]:
        actions = sum(
            record.get("event_type") == "gui_action" for record in self.trace.records
        )
        deliveries = sum(
            record.get("event_type") == "delivery" for record in self.trace.records
        )
        budget = self.budget_ledger.snapshot()
        completed = {result.activation_id for result in self.activations}
        interrupted_steps = sum(
            row.get("event_type") == "policy_step"
            and row.get("data", {}).get("activation_id") not in completed
            and row.get("data", {}).get("action", {}).get("action_type") not in {None, "", "unknown", "error_env"}
            for row in self.trace.records
        )
        return {
            "turns": budget["counters"]["activations"],
            "steps": sum(result.steps for result in self.activations) + interrupted_steps,
            "step_unit": "executable_action",
            "reasoning_steps": sum(row.get("event_type") == "policy_step" for row in self.trace.records),
            "tool_calls": budget["counters"]["tool_calls"],
            "automatic_observations": budget["counters"]["automatic_observations"],
            "personal_data_tool_calls": (
                self.personal_data_adapter.tool_calls
                if self.personal_data_adapter is not None
                else 0
            ),
            "gui_actions": actions,
            "polls": self.poll_count,
            "deliveries": deliveries,
            "model_calls": self.model.model_calls,
            "model_phase_usage": self.model.phase_usage(),
            "provider_model_identity": self.model.provider_model_identity(),
            **summarize_model_usage(self.trace.records),
            "episode_budget": budget,
            "budget_contract": self.benchmark_metadata()["budget"],
            "budget_exhausted_activations": sum(
                result.terminal_reason in {"step_budget_exhausted", "episode_budget_exhausted"}
                for result in self.activations
            ),
            "raw_sensitive_fields_exposed_to_model": (
                len(self.model.sensitive_input_fields | self.model.sensitive_output_fields)
                if self.personal_data_adapter is not None
                else None
            ),
            "raw_sensitive_field_exposure_breakdown": (
                {
                    "model_input_fields": sorted(self.model.sensitive_input_fields),
                    "model_output_fields": sorted(self.model.sensitive_output_fields),
                }
                if self.personal_data_adapter is not None
                else None
            ),
            "elapsed_ms": int(
                (time.monotonic() - self.trace.started_monotonic) * 1_000
            ),
        }


def build_mobileworld_subject(
    *,
    session_id: str,
    config: ModelConfig,
    serial: str = "emulator-5554",
    adb_path: str | None = None,
    mobileworld_root: str | Path = DEFAULT_MOBILEWORLD_ROOT,
    runs_root: str | Path = DEFAULT_MOBILEWORLD_RUNS_ROOT,
    max_steps_per_activation: int = DEFAULT_MOBILEWORLD_MAX_STEPS,
    max_model_calls: int | None = None,
    poll_schedule_description: str | None = None,
    personal_data_tools: PortablePersonalDataTools | None = None,
    step_wait_time: float = DEFAULT_MOBILEWORLD_STEP_WAIT_TIME,
    image_policy: str = "upstream",
    context_policy: str = "cumulative",
    poll_policy: str = "fixed",
    max_estimated_cost_usd: float | None = None,
    max_wall_time_seconds: float | None = None,
) -> tuple[MobileWorldSourceInfo, MobileWorldScenarioSubject, GuiTrace]:
    if poll_policy not in {"fixed", "agent_scheduled"}:
        raise ValueError("unsupported MobileWorld poll policy")
    if context_policy not in MOBILEWORLD_CONTEXT_POLICIES:
        raise ValueError(f"context_policy must be one of {MOBILEWORLD_CONTEXT_POLICIES}")
    if image_policy not in MOBILEWORLD_IMAGE_POLICIES:
        raise ValueError(f"image_policy must be one of {MOBILEWORLD_IMAGE_POLICIES}")
    if max_model_calls is not None and (
        isinstance(max_model_calls, bool) or not isinstance(max_model_calls, int) or max_model_calls < 1
    ):
        raise ValueError("max_model_calls must be a positive integer")
    info, modules = load_mobileworld_modules(mobileworld_root)
    trace = GuiTrace(Path(runs_root) / session_id)
    # Upstream debug logging prints complete prompts and responses.  Those may
    # contain a consented portable-profile value, so suppress the redundant
    # console plane and retain only this adapter's redacted JSONL trajectory.
    loguru = importlib.import_module("loguru")
    loguru.logger.disable("mobile_world")
    trace.record(
        "upstream_logging_policy",
        namespace="mobile_world",
        console_logging_enabled=False,
        reason="redacted_adapter_trajectory_is_authoritative",
    )
    budget_ledger = EpisodeBudgetLedger(
        trace.run_dir / "episode_budget.json",
        system="mobileworld_gui",
        limits={**({"max_model_calls": max_model_calls} if max_model_calls is not None else {}),
                **({"max_wall_time_seconds": max_wall_time_seconds} if max_wall_time_seconds is not None else {}),
                **_cost_budget_limits(config.model, max_estimated_cost_usd)},
    )
    personal_data_adapter = (
        MobileWorldPortablePersonalDataAdapter(
            personal_data_tools,
            trace=trace,
            budget_ledger=budget_ledger,
        )
        if personal_data_tools is not None
        else None
    )
    model = MobileWorldOpenAIModel(
        config,
        trace,
        budget_ledger=budget_ledger,
        personal_data_tools=personal_data_tools,
    )
    env = MobileWorldAdbEnv(
        trace,
        session_id=session_id,
        budget_ledger=budget_ledger,
        serial=serial,
        adb_path=adb_path,
        personal_data_adapter=personal_data_adapter,
        step_wait_time=step_wait_time,
        source_root=info.root,
    )
    display_size = env.phone.display_size()
    if (
        not isinstance(display_size, tuple)
        or len(display_size) != 2
        or any(int(value) <= 0 for value in display_size)
    ):
        raise MobileWorldGuiError("cannot resolve frozen phone display size")
    env._last_size = (int(display_size[0]), int(display_size[1]))
    if poll_policy == "agent_scheduled":
        env.poll_scheduler = AgentPollScheduler(
            trace.run_dir / "poll_registrations.json",
            clock_ms=lambda: observe_delivery_time(env.phone.serial, env.phone.adb),
        )
        poll_schedule_description = POLLING_GUIDANCE
    model_size = tuple(max(1, int(side * min(1.0, 1920 / max(display_size)))) for side in display_size)
    trace.record(
        "controller_coordinate_contract",
        coordinate_space="physical_screenshot_pixels",
        scope="parsed_action_execution_only; model_coordinates_are_declared_by_upstream",
        width=env._last_size[0],
        height=env._last_size[1],
    )
    schemas = (
        [copy.deepcopy(item) for item in portable_personal_data_tool_schemas()]
        if personal_data_tools is not None
        else []
    )
    if env.poll_scheduler is not None:
        schemas.extend(poll_tool_schemas())
    # Keep the two arms on the same provider-level sampling contract.  The
    # project config deliberately uses provider defaults unless an explicit
    # token cap exists; several current chat-compatible models reject legacy
    # ``temperature=0`` or ``max_tokens`` fields even though older MobileWorld
    # examples supplied both.
    runtime_conf: dict[str, Any] = {
        "history_n_images": 3,
        "temperature": None,
    }
    if config.max_tokens is not None:
        runtime_conf["max_tokens"] = config.max_tokens
    agent = modules.general_e2e.GeneralE2EAgentMCP(
        model_name=config.model,
        llm_base_url=config.base_url,
        api_key=config.api_key,
        observation_type="screenshot",
        runtime_conf=runtime_conf,
        tools=schemas,
        **({"scale_factor": model_size} if image_policy == "pixels_1920" else {}),
    )
    if image_policy == "pixels_1920" and (
        agent.scale_factor != model_size or "claude" in config.model.lower()
    ):
        raise ValueError("pixels_1920 cannot override an upstream model-specific image policy")
    # Default preserves upstream's model-specific behavior. The explicit pixel
    # mode supplies its documented tuple frame and resized wire images; the
    # original upstream parser remains the only conversion to device pixels.
    model.upstream_configuration = {
        "revision": info.revision,
        "coordinate_and_image_policy": "upstream_general_e2e" if image_policy == "upstream" else image_policy,
        "image_policy": image_policy,
        **({"model_image_size": model_size, "display_size": display_size,
            "image_detail": "original", "resize_long_edge_limit": 1920}
           if image_policy == "pixels_1920" else {}),
        "scale_factor": agent.scale_factor,
        "adaptive_resize": agent._use_adaptive_resize,
        "history_n_images": agent.history_n_images,
        "activation_context_policy": context_policy,
        "step_wait_time": env.step_wait_time,
        "transport_owner": "benchmark_shared_transport",
        "temperature": None,
        "output_token_cap": config.max_tokens,
        "transport_note": "provider-default sampling and optional explicit cap follow the shared benchmark config",
    }
    trace.record("upstream_configuration", **model.upstream_configuration)

    platform_prompt = _platform_prompt_extension(env.public_app_directory)

    def strict_completion(
        _agent: Any,
        model: str,
        messages: list[dict[str, Any]],
        **kwargs: Any,
    ) -> str:
        kwargs.pop("retry_times", None)
        kwargs.pop("stream", None)
        if messages and isinstance(messages[0].get("content"), str):
            system_prompt = str(messages[0]["content"])
            if _PLATFORM_PROMPT_MARKER not in system_prompt:
                messages[0]["content"] = system_prompt + "\n\n" + platform_prompt
        if image_policy == "pixels_1920":
            messages = _pixel_image_messages(
                messages, display_size=display_size, model_size=model_size, trace=trace,
            )
        return model_client.complete(model=model, messages=messages, **kwargs)

    model_client = model
    agent.openai_chat_completions_create = MethodType(strict_completion, agent)

    original_get_user_message = agent._get_user_message

    def continuous_user_message(
        _agent: Any,
        img_data: Any,
        tool_call_res: Any,
        ask_user_response_res: Any,
        instruction: str | None = None,
    ) -> dict[str, Any]:
        message = original_get_user_message(
            img_data,
            tool_call_res,
            ask_user_response_res,
            instruction=instruction,
        )
        if (
            img_data is not None
            and (tool_call_res is not None or ask_user_response_res is not None)
            and not any(
                isinstance(item, Mapping) and item.get("type") == "image_url"
                for item in message.get("content", [])
            )
        ):
            message["content"].append({"type": "image_url", "image_url": img_data})
        return message

    agent._get_user_message = MethodType(continuous_user_message, agent)

    def decode_original_action(raw_response: str) -> Mapping[str, Any]:
        _thought, action_text = modules.general_e2e.parse_action(raw_response)
        decoded = modules.parsers.parse_json_markdown(action_text)
        if not isinstance(decoded, Mapping):
            raise MobileWorldGuiError("MobileWorld action is not a JSON object")
        return dict(decoded)

    return info, MobileWorldScenarioSubject(
        agent,
        env,
        model,
        trace,
        budget_ledger=budget_ledger,
        action_decoder=decode_original_action,
        max_steps_per_activation=max_steps_per_activation,
        poll_schedule_description=poll_schedule_description,
        personal_data_adapter=personal_data_adapter,
        context_policy=context_policy,
    ), trace


__all__ = [
    "DEFAULT_MOBILEWORLD_MAX_STEPS",
    "DEFAULT_MOBILEWORLD_ROOT",
    "DEFAULT_MOBILEWORLD_RUNS_ROOT",
    "DEFAULT_MOBILEWORLD_STEP_WAIT_TIME",
    "MOBILEWORLD_EXPECTED_REVISION",
    "MobileWorldAdbEnv",
    "MobileWorldGuiError",
    "MobileWorldOpenAIModel",
    "MobileWorldScenarioSubject",
    "MobileWorldSourceInfo",
    "build_mobileworld_subject",
    "inspect_mobileworld_source",
    "load_mobileworld_modules",
]
