from __future__ import annotations

import importlib.util
import sys
from dataclasses import replace
from pathlib import Path
from types import ModuleType
from typing import Any

from osnativeworld.core.tool_gateway import ToolGateway
from osnativeworld.core.types import ActivationSnapshot, RunResult
from osnativeworld.model_config import ModelConfig
from osnativeworld.runtimes.structured_tool import OpenAIToolModelClient, StructuredToolRuntime

from .compatibility import ExternalPhoneHarnessInfo, inspect_external_phoneharness


class PhoneHarnessCompatibilityError(RuntimeError):
    pass


def _load_external_client(info: ExternalPhoneHarnessInfo) -> type:
    module_name = f"_osnativeworld_phoneharness_client_{info.revision[:12]}"
    module = sys.modules.get(module_name)
    if module is None:
        spec = importlib.util.spec_from_file_location(module_name, info.client_path)
        if spec is None or spec.loader is None:
            raise PhoneHarnessCompatibilityError("cannot load external PhoneHarness client")
        module = importlib.util.module_from_spec(spec)
        sys.modules[module_name] = module
        try:
            spec.loader.exec_module(module)
        except Exception:
            sys.modules.pop(module_name, None)
            raise
    client = getattr(module, "OpenAICompatClient", None)
    if not isinstance(module, ModuleType) or not isinstance(client, type):
        raise PhoneHarnessCompatibilityError("external PhoneHarness client API is incompatible")
    return client


class PhoneHarnessTransport:
    """Narrow external transport; no PhoneHarness server, registry, or history is used."""

    def __init__(self, info: ExternalPhoneHarnessInfo, config: ModelConfig):
        client_type = _load_external_client(info)
        self._client = client_type(
            base_url=config.base_url,
            api_key=config.api_key,
            model=config.model,
            api_format=config.api_format,
            timeout_seconds=config.timeout_seconds,
            max_retries=config.max_retries,
        )

    def chat_completion(self, **kwargs: Any) -> Any:
        return self._client.chat_completion(**kwargs)


class PhoneHarnessRuntime:
    """External PhoneHarness model transport behind OSNativeWorld semantics."""

    name = "phoneharness_external"

    def __init__(
        self,
        gateway: ToolGateway,
        config: ModelConfig,
        *,
        phoneharness_root: str | Path,
        allow_unlicensed_local: bool = False,
        step_budget: int = 8,
        deadline_ms: int = 120_000,
    ) -> None:
        self.step_budget = max(1, step_budget)
        self.deadline_ms = max(1, deadline_ms)
        self.info = inspect_external_phoneharness(phoneharness_root)
        if not self.info.revision_matches_pin:
            raise PhoneHarnessCompatibilityError(
                f"PhoneHarness revision mismatch: expected pinned {self.info.public_dict()['pinned_revision']}, "
                f"got {self.info.revision}"
            )
        if not self.info.publication_eligible and not allow_unlicensed_local:
            raise PhoneHarnessCompatibilityError(
                "PhoneHarness asset is not publication-eligible; pass allow_unlicensed_local=True only for local evaluation"
            )
        # The external client has internal retries and no cancellation hook.
        # Disable transport retries and bound each request to its share of the
        # activation deadline; whole-activation retry remains OSNative-owned.
        per_request_timeout = max(
            1.0,
            (self.deadline_ms / 1_000 - 1.0) / self.step_budget,
        )
        self.effective_config = replace(
            config,
            timeout_seconds=min(config.timeout_seconds, per_request_timeout),
            max_retries=1,
        )
        transport = PhoneHarnessTransport(self.info, self.effective_config)
        model = OpenAIToolModelClient(transport, self.effective_config)
        self._runtime = StructuredToolRuntime(
            gateway,
            model,
            step_budget=self.step_budget,
            deadline_ms=self.deadline_ms,
        )
        self.version = f"phoneharness:{self.info.revision}"

    def run(self, activation: ActivationSnapshot) -> RunResult:
        return self._runtime.run(activation)

    def compatibility_report(self) -> dict[str, object]:
        return self.info.public_dict() | {
            "runtime": self.name,
            "runtime_version": self.version,
            "integration_boundary": "external_model_transport_only",
            "transport_timeout_seconds": self.effective_config.timeout_seconds,
            "transport_max_retries": self.effective_config.max_retries,
        }
