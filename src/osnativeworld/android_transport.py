"""Typed failures for the durable Android transport boundary."""

from __future__ import annotations


class AndroidTransportEpochLost(RuntimeError):
    """The provider cursor identity no longer belongs to the bound epoch.

    This is intentionally narrower than an ordinary ADB/provider failure.  A
    caller may retry timeouts, lease expiry, and temporary provider errors, but
    it must stop before scheduling more Core work once the stable provider
    session has been replaced or removed.
    """
