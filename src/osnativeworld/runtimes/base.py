from __future__ import annotations

from typing import Protocol

from osnativeworld.core.types import ActivationSnapshot, RunResult


class Runtime(Protocol):
    name: str

    def run(self, activation: ActivationSnapshot) -> RunResult:
        ...
