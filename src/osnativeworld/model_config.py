from __future__ import annotations

import os
import math
import re
from dataclasses import dataclass, field
from pathlib import Path
from typing import Mapping
from urllib.parse import urlsplit, urlunsplit


class ModelConfigError(ValueError):
    pass


def read_dotenv(path: str | Path) -> dict[str, str]:
    """Read the small KEY=VALUE subset used by local model configuration.

    The file is parsed as data rather than sourced as shell code. Existing
    process environment variables are applied separately by ``from_env``.
    """

    values: dict[str, str] = {}
    dotenv = Path(path)
    if not dotenv.exists():
        return values
    for number, raw in enumerate(dotenv.read_text(encoding="utf-8").splitlines(), start=1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        if line.startswith("export "):
            line = line[7:].strip()
        if "=" not in line:
            raise ModelConfigError(f"invalid dotenv entry at {dotenv}:{number}")
        key, value = line.split("=", 1)
        key = key.strip()
        value = value.strip()
        if not key:
            raise ModelConfigError(f"empty dotenv key at {dotenv}:{number}")
        if len(value) >= 2 and value[0] == value[-1] and value[0] in {"'", '"'}:
            value = value[1:-1]
        values[key] = value
    return values


def runtime_model_env(
    dotenv_path: str | Path = ".env", *, environ: Mapping[str, str] | None = None,
) -> dict[str, str]:
    """Resolve the same model settings for computer and Android runtimes."""
    config = ModelConfig.from_env(dotenv_path=dotenv_path, environ=environ)
    values = read_dotenv(dotenv_path)
    values.update(dict(os.environ if environ is None else environ))
    values.update(OPENAI_API_KEY=config.api_key, OPENAI_MODEL=config.model,
                  OPENAI_BASE_URL=config.base_url)
    return runtime_model_values(values)


def runtime_model_values(values: Mapping[str, str]) -> dict[str, str]:
    """Validate model settings supplied as data, without reading files or env."""
    def required(name: str, *aliases: str) -> str:
        value = next((values[key] for key in (name, *aliases) if values.get(key)), "")
        if not isinstance(value, str) or not value.strip():
            raise ModelConfigError(f"{name} is required")
        if any(c in value for c in "\r\n\0"):
            raise ModelConfigError("model settings must be single-line values")
        return value.strip()

    api_key = required("OPENAI_API_KEY", "OSA_MODEL_API_KEY")
    model = required("OPENAI_MODEL", "model", "OSA_MODEL_ID")
    endpoint = required("OPENAI_BASE_URL", "OSA_MODEL_BASE_URL")
    if not re.fullmatch(r"[A-Za-z0-9._:/-]+", model):
        raise ModelConfigError("invalid model identifier")
    try:
        url = urlsplit(endpoint)
        valid_url = (url.scheme in {"http", "https"} and bool(url.hostname)
                     and url.username is None and url.password is None and not url.query and not url.fragment
                     and not any(c.isspace() for c in endpoint))
        url.port  # Reject malformed or out-of-range port numbers.
    except ValueError:
        valid_url = False
    if not valid_url:
        raise ModelConfigError("OPENAI_BASE_URL must be an HTTP(S) API endpoint without URL credentials or a query")
    base_url = urlunsplit((url.scheme, url.netloc, url.path.rstrip("/") or "/v1", "", ""))
    aliases = {
        "chat": "openai-completions", "chat_completion": "openai-completions",
        "chat_completions": "openai-completions", "openai_completions": "openai-completions",
        "responses": "openai-responses", "openai_responses": "openai-responses",
    }

    def api_name(value: str) -> str:
        selected = aliases.get(value.strip().lower().replace("-", "_"))
        if selected is None:
            raise ModelConfigError("model API must be chat_completions or responses")
        return selected

    api_format = values.get("OPENAI_API_FORMAT", "").strip()
    api = api_name(api_format) if api_format else "openai-completions"
    if values.get("OSA_MODEL_API", "").strip():
        legacy_api = api_name(values["OSA_MODEL_API"])
        if api_format and legacy_api != api:
            raise ModelConfigError("OPENAI_API_FORMAT conflicts with OSA_MODEL_API")
        api = legacy_api
    legacy_input = values.get("OSA_MODEL_INPUT", "").strip()
    mode = values.get("OSA_OBSERVATION_MODE", "").strip() or ("text" if legacy_input == "text" else "hybrid")
    if mode not in {"text", "hybrid"} or legacy_input not in {"", "text", "text,image"}:
        raise ModelConfigError("observation mode must be text or hybrid")
    model_input = "text" if mode == "text" else "text,image"
    if legacy_input and legacy_input != model_input:
        raise ModelConfigError("OSA_OBSERVATION_MODE conflicts with OSA_MODEL_INPUT")
    result = {
        "OSA_MODEL_API_KEY": api_key, "OSA_MODEL_BASE_URL": base_url,
        "OSA_MODEL_ID": model, "OSA_MODEL_API": api,
        "OSA_OBSERVATION_MODE": mode, "OSA_MODEL_INPUT": model_input,
    }
    surface = values.get("OSA_APPFUNCTION_SURFACE", "all").strip()
    if surface not in {"all", "paper-main", "paper-main-plus-travelers", "none"}:
        raise ModelConfigError("OSA_APPFUNCTION_SURFACE must be all, paper-main, paper-main-plus-travelers or none")
    result["OSA_APPFUNCTION_SURFACE"] = surface
    native = values.get("OSA_NATIVE_OPERATIONS", "on").strip()
    if native not in {"on", "off"}:
        raise ModelConfigError("OSA_NATIVE_OPERATIONS must be on or off")
    if native == "off":  # recorded only for the ablation, so existing identities are unchanged
        result["OSA_NATIVE_OPERATIONS"] = native
    subscriptions = values.get("OSA_NATIVE_SUBSCRIPTIONS", "drop").strip()
    if subscriptions not in {"drop", "keep"}:
        raise ModelConfigError("OSA_NATIVE_SUBSCRIPTIONS must be drop or keep")
    if subscriptions == "keep":
        if native != "off":
            raise ModelConfigError("OSA_NATIVE_SUBSCRIPTIONS=keep applies only with OSA_NATIVE_OPERATIONS=off")
        result["OSA_NATIVE_SUBSCRIPTIONS"] = subscriptions
    event_sources = values.get("OSA_EVENT_SOURCES", "all").strip()
    if event_sources not in {"all", "time"}:
        raise ModelConfigError("OSA_EVENT_SOURCES must be all or time")
    if event_sources == "time":  # recorded only for the ablation, so existing identities are unchanged
        result["OSA_EVENT_SOURCES"] = event_sources
    task_layer = values.get("OSA_TASK_LAYER", "on").strip()
    if task_layer not in {"on", "off"}:
        raise ModelConfigError("OSA_TASK_LAYER must be on or off")
    if task_layer == "off":  # recorded only for the ablation, so existing identities are unchanged
        result["OSA_TASK_LAYER"] = task_layer
    effort = values.get("OSA_MODEL_REASONING_EFFORT", "").strip()
    activation = values.get("OSA_ACTIVATION_MODE", "standard").strip()
    if activation not in {"standard", "rolling"}:
        raise ModelConfigError("OSA_ACTIVATION_MODE must be standard or rolling")
    result["OSA_ACTIVATION_MODE"] = activation
    if "OSA_INTENT_REVIEW" in values:
        review = values["OSA_INTENT_REVIEW"].strip()
        if review not in {"on", "off"}:
            raise ModelConfigError("OSA_INTENT_REVIEW must be on or off")
        result["OSA_INTENT_REVIEW"] = review
    if effort:
        if effort not in {"off", "minimal", "low", "medium", "high", "xhigh"}:
            raise ModelConfigError("unsupported reasoning effort")
        result["OSA_MODEL_REASONING_EFFORT"] = effort
    temperature = values.get("OSA_MODEL_TEMPERATURE", "").strip()
    if temperature:
        try:
            number = float(temperature)
        except ValueError:
            raise ModelConfigError("temperature must be between 0 and 2") from None
        if not math.isfinite(number) or not 0 <= number <= 2:
            raise ModelConfigError("temperature must be between 0 and 2")
        result["OSA_MODEL_TEMPERATURE"] = temperature
    system_role = values.get("OSA_MODEL_SYSTEM_ROLE", "").strip()
    if system_role:
        if system_role not in {"0", "1"}:
            raise ModelConfigError("OSA_MODEL_SYSTEM_ROLE must be 0 or 1")
        result["OSA_MODEL_SYSTEM_ROLE"] = system_role
    tokens_field = values.get("OSA_MODEL_MAX_TOKENS_FIELD", "").strip()
    if tokens_field:
        if tokens_field not in {"max_tokens", "max_completion_tokens"}:
            raise ModelConfigError("OSA_MODEL_MAX_TOKENS_FIELD must be max_tokens or max_completion_tokens")
        result["OSA_MODEL_MAX_TOKENS_FIELD"] = tokens_field
    output_cap = values.get("OSA_MODEL_MAX_OUTPUT_TOKENS")
    if output_cap is not None:
        if not re.fullmatch(r"[1-9][0-9]*", output_cap) or int(output_cap) > 2**53 - 1:
            raise ModelConfigError("OSA_MODEL_MAX_OUTPUT_TOKENS must be a positive safe integer")
        result["OSA_MODEL_MAX_OUTPUT_TOKENS"] = output_cap
    for key, minimum, maximum in (
        ("OSA_MODEL_MAX_RETRIES", 0, 100),
        ("OSA_MODEL_FIRST_REQUEST_TIMEOUT_S", 1, 600),
        ("OSA_MODEL_RETRY_REQUEST_TIMEOUT_S", 1, 600),
        ("OSA_MODEL_RECOVERY_WAIT_S", 0, 3600),
    ):
        if key not in values:
            continue
        raw = values[key]
        if not re.fullmatch(r"0|[1-9][0-9]*", raw) or not minimum <= int(raw) <= maximum:
            raise ModelConfigError(f"{key} must be an integer between {minimum} and {maximum}")
        result[key] = raw
    return result


@dataclass(frozen=True)
class ModelConfig:
    base_url: str
    api_key: str = field(repr=False)
    model: str = ""
    api_format: str | None = None
    timeout_seconds: float = 120.0
    max_retries: int = 3
    max_tokens: int | None = None
    # Optional actor-specific sampling setting. Transports keep explicit call-site
    # control; loading this field never changes the evaluated Agent's settings.
    temperature: float | None = None

    @classmethod
    def from_env(
        cls,
        *,
        dotenv_path: str | Path = ".env",
        environ: Mapping[str, str] | None = None,
    ) -> "ModelConfig":
        dotenv = Path(dotenv_path)
        if os.name == "posix" and dotenv.exists() and dotenv.stat().st_mode & 0o077:
            raise ModelConfigError(f"dotenv permissions must be 0600: {dotenv}")
        values = read_dotenv(dotenv)
        values.update(dict(os.environ if environ is None else environ))
        base_url = values.get("OPENAI_BASE_URL", "").strip()
        api_key = values.get("OPENAI_API_KEY", "").strip()
        model = (values.get("OPENAI_MODEL") or values.get("model") or "").strip()
        if not base_url:
            raise ModelConfigError("OPENAI_BASE_URL is required")
        if not api_key:
            raise ModelConfigError("OPENAI_API_KEY is required")
        if not model:
            raise ModelConfigError("OPENAI_MODEL (or legacy lowercase model) is required")
        api_format = (values.get("OPENAI_API_FORMAT") or "").strip() or None
        raw_max_tokens = values.get("OSNATIVEWORLD_MODEL_MAX_TOKENS", "").strip()
        max_tokens = int(raw_max_tokens) if raw_max_tokens else None
        if max_tokens is not None and max_tokens <= 0:
            raise ModelConfigError("OSNATIVEWORLD_MODEL_MAX_TOKENS must be positive")
        return cls(
            base_url=base_url,
            api_key=api_key,
            model=model,
            api_format=api_format,
            timeout_seconds=float(values.get("OSNATIVEWORLD_MODEL_TIMEOUT", "120")),
            max_retries=int(values.get("OSNATIVEWORLD_MODEL_RETRIES", "3")),
            max_tokens=max_tokens,
        )

    def public_dict(self) -> dict[str, object]:
        public: dict[str, object] = {
            "base_url": self.base_url,
            "model": self.model,
            "api_format": self.api_format or "auto",
            "timeout_seconds": self.timeout_seconds,
            "max_retries": self.max_retries,
        }
        if self.max_tokens is not None:
            public["max_tokens"] = self.max_tokens
        if self.temperature is not None:
            public["temperature"] = self.temperature
        return public
