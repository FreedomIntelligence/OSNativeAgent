"""Durable, append-only host recovery records; never subject observations."""
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import re
import threading


class LifecycleJournal:
    def __init__(self, directory):
        self.directory = Path(directory)
        self.directory.mkdir(mode=0o700, parents=True, exist_ok=False)
        self._sequence = 0
        self._lock = threading.Lock()

    def checkpoint(self, name):
        if not re.fullmatch(r"[a-z_-]+", name):
            raise ValueError("Invalid lifecycle evidence name")

        def save(evidence):
            with self._lock:
                self._sequence += 1
                path = self.directory / f"{self._sequence:04d}-{name}.json"
                value = {"recorded_at": datetime.now(timezone.utc).isoformat(),
                         "component": name, "evidence": evidence}
                with path.open("x") as stream:
                    path.chmod(0o600)
                    json.dump(value, stream, ensure_ascii=False, indent=2, allow_nan=False)
                    stream.flush()
                    os.fsync(stream.fileno())
                directory_fd = os.open(self.directory, os.O_RDONLY | os.O_DIRECTORY)
                try:
                    os.fsync(directory_fd)
                finally:
                    os.close(directory_fd)
        return save
