"""Opt-in quota backoff for MobileWorld; no conversation or device operations."""
from __future__ import annotations

import json
import math
import time

from osnativeworld.runtimes.openai_compat import OpenAICompatibleTransport


def is_quota_rejection(event):
    if event.get("http_status") not in (403, 429):
        return False
    raw = str(event.get("error", ""))
    prefix = f"HTTP {event['http_status']}: "
    if not raw.startswith(prefix):
        return False
    try:
        payload, _ = json.JSONDecoder().raw_decode(raw[len(prefix):])
    except ValueError:
        return False
    failure = payload.get("error") if isinstance(payload, dict) else None
    return isinstance(failure, dict) and failure.get("code") in {
        "insufficient_user_quota", "insufficient_quota",
    }


class MobileWorldQuotaRetryTransport(OpenAICompatibleTransport):
    """Extend only explicit quota backoff, retaining the base attempt limit.

    The base transport supplies the ordinary backoff after on_retry returns.
    This callback waits only the difference and never retries an Android action.
    This transport is for subject requests without an activation deadline.
    """

    def __init__(self, config, *, quota_delay_s=300.0, on_retry=None, **kwargs):
        if not math.isfinite(quota_delay_s) or quota_delay_s <= 0:
            raise ValueError("quota_delay_s must be finite and positive")
        if kwargs.get("retry_budget_s") is not None:
            raise ValueError("quota backoff cannot override a request deadline")
        self.quota_delay_s = quota_delay_s
        self._retry_observer = on_retry
        super().__init__(config, on_retry=self._quota_backoff, **kwargs)

    def _quota_backoff(self, event):
        quota = is_quota_rejection(event)
        delay = max(event["delay_s"], self.quota_delay_s) if quota else event["delay_s"]
        # Explicit scoped request budgets must not be silently extended.
        if quota and self._request_budget.get() is not None:
            delay = event["delay_s"]
            quota = False
        if self._retry_observer is not None:
            self._retry_observer({**event, "delay_s": delay,
                                  "quota_backoff_applied": quota})
        extra = delay - event["delay_s"]
        while extra > 0:
            self._raise_if_cancelled()
            chunk = min(extra, 60.0)
            if self._sleeper is time.sleep:
                self._cancelled.wait(chunk)
            else:
                self._sleeper(chunk)
            self._raise_if_cancelled()
            extra -= chunk
