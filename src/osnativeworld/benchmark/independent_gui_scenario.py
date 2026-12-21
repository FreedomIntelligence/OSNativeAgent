"""Explicit shared scenario boundary for independently implemented subjects.

Only public user input/time enters the subject from the runner. An optional
subject-owned notification inbox can request an activation without receiving
World snapshots, future nodes, scoring or user-private fixtures. No baseline
builder or OS-native control client is instantiated by this entry point.
"""
from __future__ import annotations

from typing import Any, Mapping, Protocol


class IndependentGuiSubject(Protocol):
    trace: Any
    env: Any
    poll_scheduler: Any
    personal_data_adapter: Any

    def benchmark_metadata(self) -> Mapping[str, Any]: ...
    def start(self) -> None: ...
    def mark(self) -> int: ...
    def stage(self, marker: int) -> Mapping[str, Any]: ...
    def user_turn(self, message: str, *, stage_id: str, logical_now_ms: int): ...
    def scheduled_poll(self, due, *, stage_id: str, logical_now_ms: int): ...
    def set_user_actor(self, actor) -> None: ...
    def metrics(self) -> Mapping[str, Any]: ...


def run_independent_gui_scenario(scenario, *, subject: IndependentGuiSubject,
                                 source_info, poll_policy, **kwargs):
    from .run_androidworld_gui_scenario_v2 import run_androidworld_gui_scenario_v2
    return run_androidworld_gui_scenario_v2(
        scenario, subject=subject, source_info=source_info, independent_subject=True,
        gui_policy=str(subject.benchmark_metadata()["name"]), poll_policy=poll_policy,
        **kwargs,
    )
