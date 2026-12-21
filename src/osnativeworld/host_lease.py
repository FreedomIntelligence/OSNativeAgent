"""Process-local ownership for one Android production deployment.

The Android provider cursors are device-global per stable client identity.  A
second host process with the same deployment/device/authority could otherwise
interleave drains and acknowledgements even when it points at a different Core
database.  A non-blocking POSIX file lease prevents that unsupported topology
on the local host; the kernel releases it automatically after process death.
"""

from __future__ import annotations

import fcntl
import hashlib
import json
import os
import stat
import tempfile
from dataclasses import dataclass
from pathlib import Path


@dataclass
class AndroidHostProcessLease:
    """Exclusive local lease for one deployment/device/provider tuple."""

    path: Path
    identity: str
    _fd: int | None

    @classmethod
    def acquire(
        cls,
        *,
        deployment_id: str,
        serial: str,
        harness_authority: str,
        runtime_root: str | Path | None = None,
    ) -> "AndroidHostProcessLease":
        parts = {
            "deployment_id": str(deployment_id).strip(),
            "serial": str(serial).strip(),
            "harness_authority": str(harness_authority).strip(),
        }
        if any(not value for value in parts.values()):
            raise ValueError("production_host_lease_identity_must_not_be_empty")
        identity = json.dumps(
            parts,
            ensure_ascii=True,
            sort_keys=True,
            separators=(",", ":"),
        )
        key = hashlib.sha256(identity.encode("utf-8")).hexdigest()
        lock_dir = cls._secure_lock_dir(runtime_root)
        path = lock_dir / f"host-{key}.lock"
        flags = os.O_RDWR | os.O_CREAT | getattr(os, "O_CLOEXEC", 0)
        flags |= getattr(os, "O_NOFOLLOW", 0)
        fd = os.open(path, flags, 0o600)
        try:
            os.fchmod(fd, 0o600)
            try:
                fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError as exc:
                raise RuntimeError("production_host_already_running") from exc
            payload = json.dumps(
                {"pid": os.getpid(), **parts},
                ensure_ascii=True,
                sort_keys=True,
                separators=(",", ":"),
            ).encode("utf-8")
            os.ftruncate(fd, 0)
            os.lseek(fd, 0, os.SEEK_SET)
            os.write(fd, payload)
            os.fsync(fd)
            return cls(path=path, identity=identity, _fd=fd)
        except BaseException:
            os.close(fd)
            raise

    @staticmethod
    def _secure_lock_dir(runtime_root: str | Path | None) -> Path:
        if runtime_root is not None:
            root = Path(runtime_root)
            lock_dir = root / "osnativeworld"
        else:
            xdg_runtime = os.environ.get("XDG_RUNTIME_DIR", "").strip()
            if xdg_runtime:
                lock_dir = Path(xdg_runtime) / "osnativeworld"
            else:
                lock_dir = Path(tempfile.gettempdir()) / f"osnativeworld-{os.getuid()}"
        lock_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
        info = lock_dir.stat(follow_symlinks=False)
        if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid():
            raise RuntimeError("production_host_lock_directory_not_private")
        if info.st_mode & 0o077:
            os.chmod(lock_dir, 0o700)
            info = lock_dir.stat(follow_symlinks=False)
            if info.st_mode & 0o077:
                raise RuntimeError("production_host_lock_directory_not_private")
        return lock_dir

    @property
    def closed(self) -> bool:
        return self._fd is None

    def close(self) -> None:
        fd = self._fd
        if fd is None:
            return
        self._fd = None
        try:
            fcntl.flock(fd, fcntl.LOCK_UN)
        finally:
            os.close(fd)

    def __enter__(self) -> "AndroidHostProcessLease":
        return self

    def __exit__(self, _type, _value, _traceback) -> None:
        self.close()
