from __future__ import annotations

import json
import re
import time
from pathlib import Path
from typing import Any, Mapping


_SAFE_FILE_PART = re.compile(r"[^A-Za-z0-9._-]+")


def activation_trace_path(trace_dir: Path, activation_id: str) -> Path:
    safe_id = _SAFE_FILE_PART.sub("_", str(activation_id).strip()).strip("._")
    if not safe_id:
        safe_id = "activation"
    return Path(trace_dir) / f"{safe_id}.jsonl"


def append_activation_trace(
    trace_dir: Path | None,
    activation_id: str,
    record: Mapping[str, Any],
) -> None:
    """Append one model-visible/runtime audit record.

    These files intentionally contain prompts, observable assistant text,
    tool calls, and tool results. They never contain API credentials or
    provider-private reasoning fields.
    """

    if trace_dir is None:
        return
    destination = activation_trace_path(Path(trace_dir), activation_id)
    destination.parent.mkdir(parents=True, exist_ok=True)
    rendered = {
        "schema_version": 1,
        "recorded_at_ms": int(time.time() * 1000),
        "activation_id": activation_id,
        **dict(record),
    }
    with destination.open("a", encoding="utf-8") as handle:
        handle.write(
            json.dumps(rendered, ensure_ascii=False, separators=(",", ":"), sort_keys=True)
            + "\n"
        )
