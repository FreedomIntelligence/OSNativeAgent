"""Exclusive local ownership of one Android device during benchmark runs."""

from __future__ import annotations

import fcntl
import hashlib
import json
import os
import stat
import tempfile
from dataclasses import dataclass
from pathlib import Path


class BenchmarkDeviceInUseError(RuntimeError):
    """Another local benchmark process currently owns the Android device."""


@dataclass
class BenchmarkDeviceLease:
    """A process-scoped, crash-safe lease keyed only by Android serial."""

    path: Path
    serial: str
    _fd: int | None

    @classmethod
    def acquire(
        cls,
        *,
        serial: str,
        run_id: str,
        runner: str,
        runtime_root: str | Path | None = None,
    ) -> "BenchmarkDeviceLease":
        serial = str(serial).strip()
        run_id = str(run_id).strip()
        runner = str(runner).strip()
        if not serial or not run_id or not runner:
            raise ValueError("benchmark device lease fields must be non-empty")
        key = hashlib.sha256(serial.encode("utf-8")).hexdigest()
        lock_dir = cls._secure_lock_dir(runtime_root)
        path = lock_dir / f"benchmark-device-{key}.lock"
        flags = os.O_RDWR | os.O_CREAT | getattr(os, "O_CLOEXEC", 0)
        flags |= getattr(os, "O_NOFOLLOW", 0)
        fd = os.open(path, flags, 0o600)
        try:
            os.fchmod(fd, 0o600)
            try:
                fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError as exc:
                os.lseek(fd, 0, os.SEEK_SET)
                holder = os.read(fd, 4_096).decode("utf-8", errors="replace")
                detail = holder if holder else "unknown holder"
                raise BenchmarkDeviceInUseError(
                    f"benchmark_device_already_in_use:{detail}"
                ) from exc
            payload = json.dumps(
                {
                    "pid": os.getpid(),
                    "run_id": run_id,
                    "runner": runner,
                    "serial": serial,
                },
                ensure_ascii=True,
                sort_keys=True,
                separators=(",", ":"),
            ).encode("utf-8")
            os.ftruncate(fd, 0)
            os.lseek(fd, 0, os.SEEK_SET)
            os.write(fd, payload)
            os.fsync(fd)
            return cls(path=path, serial=serial, _fd=fd)
        except BaseException:
            os.close(fd)
            raise

    @staticmethod
    def _secure_lock_dir(runtime_root: str | Path | None) -> Path:
        if runtime_root is not None:
            lock_dir = Path(runtime_root) / "osnativeworld"
        else:
            xdg_runtime = os.environ.get("XDG_RUNTIME_DIR", "").strip()
            root = (
                Path(xdg_runtime)
                if xdg_runtime
                else Path(tempfile.gettempdir()) / f"osnativeworld-{os.getuid()}"
            )
            lock_dir = root / "benchmark-locks"
        lock_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
        info = lock_dir.stat(follow_symlinks=False)
        if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid():
            raise RuntimeError("benchmark_device_lock_directory_not_private")
        if info.st_mode & 0o077:
            os.chmod(lock_dir, 0o700)
            if lock_dir.stat(follow_symlinks=False).st_mode & 0o077:
                raise RuntimeError("benchmark_device_lock_directory_not_private")
        return lock_dir

    def close(self) -> None:
        fd = self._fd
        if fd is None:
            return
        self._fd = None
        try:
            fcntl.flock(fd, fcntl.LOCK_UN)
        finally:
            os.close(fd)

    def __enter__(self) -> "BenchmarkDeviceLease":
        return self

    def __exit__(self, _type, _value, _traceback) -> None:
        self.close()


__all__ = ["BenchmarkDeviceInUseError", "BenchmarkDeviceLease"]
