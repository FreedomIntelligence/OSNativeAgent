"""A temporary real-time window for installation, preserving the experiment clock offset."""

from contextlib import contextmanager
import time


@contextmanager
def installation_clock(device, *, wall_time=time.time, monotonic=time.monotonic):
    original_ms = int(device.command("shell", "date", "+%s%3N"))
    original_auto = device.command("shell", "settings", "get", "global", "auto_time")
    started = monotonic()
    try:
        device.command("shell", "settings", "put", "global", "auto_time", "0")
        device.command("shell", "cmd", "alarm", "set-time", str(int(wall_time() * 1000)))
        yield
    finally:
        # Restore the original scenario time plus elapsed duration, including
        # when installation fails. Never leave the experiment anchored to today.
        restored = original_ms + int((monotonic() - started) * 1000)
        device.command("shell", "cmd", "alarm", "set-time", str(restored))
        if original_auto == "null":
            device.command("shell", "settings", "delete", "global", "auto_time")
        else:
            device.command("shell", "settings", "put", "global", "auto_time", original_auto)
