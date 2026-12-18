"""Bounded timeout recovery for explicitly read-only evaluator ADB commands."""

from __future__ import annotations

import logging
import subprocess
import time
from typing import Callable, Sequence


_LOGGER = logging.getLogger(__name__)


def run_readback_command(
    process_runner: Callable[..., subprocess.CompletedProcess[str]],
    command: Sequence[str],
    *,
    timeout_s: float,
    read_only: bool = False,
) -> subprocess.CompletedProcess[str]:
    # Callers mark only allowlisted Provider queries and atomic snapshot reads.
    # Writes keep one attempt even when their lost response looks transient.
    is_content_read = tuple(command[3:6]) in {
        ("shell", "content", "query"),
        ("shell", "content", "call"),
    }
    max_attempts = 3 if read_only and is_content_read else 1
    command_timeout = timeout_s
    started = time.monotonic()
    for attempt in range(max_attempts):
        try:
            completed = process_runner(
                command, capture_output=True, text=True,
                timeout=command_timeout, check=False,
            )
        except subprocess.TimeoutExpired:
            retry = attempt + 1 < max_attempts
            _LOGGER.warning(
                "ADB readback timeout: serial=%s read_only=%s attempt=%s/%s "
                "timeout_s=%s retry=%s",
                command[2], read_only, attempt + 1, max_attempts,
                command_timeout, retry,
            )
            if not retry:
                raise
            command_timeout = max(command_timeout, 30.0)
            time.sleep(0.5)
            continue
        if attempt:
            _LOGGER.warning(
                "ADB readback transport returned: serial=%s failed_attempts=%s "
                "elapsed_s=%.3f returncode=%s",
                command[2], attempt, time.monotonic() - started, completed.returncode,
            )
        return completed
    raise AssertionError("ADB attempt loop exhausted without a result or exception")
