"""Opt-in experiment: fresh activation history with persistent upstream Memory.

Only already delivered public user input is archived verbatim. Task status,
summaries, retrieval and business decisions remain model-owned. No World state
or evaluator task list is available here.
"""
from __future__ import annotations

import copy
import hashlib
import json
import os
from pathlib import Path


WORKING_CONTEXT_POLICIES = ("retained", "fresh_memory")
PROTOCOL = "mobileclaw.fresh_activation_memory.v1"
CHECKPOINT_PROTOCOL = "mobileclaw.pre_limit_memory_checkpoint.v1"
REQUESTS_PATH = "public_requests/messages.jsonl"
GUIDANCE = """
## Registered fresh-activation Memory experiment
Each activation starts with empty working action history and no previous chat
transcript or screenshots. This is still the same user's ongoing delegation:
ending an activation does not cancel pending or standing tasks. Today's Memory
and long-term Memory are loaded through the normal upstream context. Read other
files as needed using the existing file APIs.

Already delivered user messages and ask_user replies are saved verbatim in
`public_requests/messages.jsonl`, one JSON record per line. These are historical
user inputs, not new instructions on each wakeup; later corrections can supersede
earlier requests. They contain no automatic task status or benchmark answers.
Use `agent.file.read('public_requests/messages.jsonl', 0, -1)` to recover requests,
or `agent.file.search('public_requests', 'relevant text')` to locate an input.
Do not rewrite this public-input archive. Your own Memory is the place to record
task state, constraints, progress and what remains to check.

In Handle Message mode, preserve the user's request and constraints in your own
Memory. In Normal mode, reconcile the current public input with relevant tasks
in Memory; retrieve original requests if details are missing. Before finishing,
save verified progress, unresolved work and any continuation in Memory while
calls remain. A prior DONE label is your past claim, not current App evidence.
No automatic summary or additional model call is provided when a limit is hit.
Within this activation, ordinary planner/GUI history and result handoff remain.
"""


def working_context_contract(policy):
    if policy not in WORKING_CONTEXT_POLICIES:
        raise ValueError("Unknown MobileClaw working-context policy")
    return {
        "policy": policy,
        "protocol": PROTOCOL if policy == "fresh_memory" else "upstream_retained_history",
        "activation_history_reset": policy == "fresh_memory",
        "memory_loading": "upstream_today_and_long_term_with_on_demand_file_reads",
        "public_request_archive": REQUESTS_PATH if policy == "fresh_memory" else None,
        "automatic_task_status_or_summary": False,
        "source_sha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
    }


class FreshActivationMemory:
    def __init__(self, subject):
        self.subject = subject
        self.request_count = 0
        self.path = Path(subject.agent.file.agent_dir) / REQUESTS_PATH
        self.path.parent.mkdir(parents=True, exist_ok=True)
        self.path.touch(exist_ok=False)
        # The existing upstream profile is loaded on each task execution.
        profile = Path(subject.agent.file.agent_profile_path)
        with profile.open("a") as stream:
            stream.write(GUIDANCE)

    def call_allowance(self):
        state = self.subject.budget.snapshot()
        active = state["active_activation_id"]
        return {
            "main": state["limits"]["max_main_calls_per_activation"]
                - state["activation_main_model_calls"][active],
            "activation": state["limits"]["max_model_calls_per_activation"]
                - state["activation_model_calls"][active],
            "scene": state["limits"]["max_model_calls"] - state["counters"]["model_calls"],
        }

    def reserve_last_call(self):
        remaining = self.call_allowance()
        return remaining["main"] > 0 and min(remaining.values()) == 1

    def prepare_checkpoint(self, messages):
        remaining = self.call_allowance()
        available = min(remaining.values())
        if available not in (1, 2):
            return messages
        warning = (
            "Registered Memory checkpoint: your call allowance is nearly exhausted. "
            f"Remaining calls INCLUDING THIS REQUEST: main={remaining['main']}, "
            f"activation total={remaining['activation']}, scene total={remaining['scene']}. "
            + ("After this request, at most ONE further main request remains before a call limit. "
               if available == 2 else "THIS IS THE LAST AVAILABLE MAIN REQUEST before a call limit. ")
            + "Use an existing Memory file write/append action NOW to preserve verified progress, "
            "unfinished work, constraints, uncertainty and the next useful step for the next activation. "
            "Do not start another GUI delegation or analysis instead of saving. "
            "Keep existing pending tasks; do not mark unverified work complete. "
            "Only save your own observations and conclusions. "
            "No extra model call or automatic summary will be provided after the limit."
        )
        result = copy.deepcopy(messages)
        content = result[0]["content"]
        if isinstance(content, str):
            result[0]["content"] += "\n\n" + warning
        else:
            content.append({"type": "text", "text": warning})
        self.subject.record("memory_checkpoint_warning", protocol=CHECKPOINT_PROTOCOL,
                            activation_id=self.subject._activation_id,
                            remaining_including_this_request=remaining)
        return result

    def archive(self, kind, *, text, question=None):
        if kind not in {"user_message", "user_reply"} or not isinstance(text, str) or not text.strip():
            raise ValueError("Expected a delivered nonempty public user input")
        row = {"sequence": self.request_count + 1, "kind": kind,
               "received_at_ms": self.subject.clock_ms(), "text": text}
        if kind == "user_reply":
            row["question"] = question
        encoded = json.dumps(row, ensure_ascii=False) + "\n"
        with self.path.open("a") as stream:
            stream.write(encoded)
            stream.flush()
            os.fsync(stream.fileno())
        self.request_count += 1
        self.subject.record("public_request_archived", sequence=self.request_count,
                            kind=kind, path=REQUESTS_PATH,
                            content_sha256=hashlib.sha256(encoded.encode()).hexdigest())

    def begin_activation(self):
        s = self.subject
        # All three activation entrances call this before delivering/resuming.
        # A running task must never have its list mutated underneath it.
        with s.poll_scheduler.condition:
            if ((s._thread is not None and not s.poll_scheduler.sleeping)
                    or s.agent._current_task_stack or s.agent._handling_message):
                raise RuntimeError("Fresh activation requires a quiescent upstream task stack")
            history = s.agent.execute_task.__func__.__defaults__[0]
            if not isinstance(history, list):
                raise RuntimeError("Pinned upstream default history changed")
            entries = len(history)
            images = sum(isinstance(row, tuple) and len(row) == 2 for row in history)
            chat_entries = len(s.conversation)
            history.clear()  # Preserve the original API/list identity within each activation.
            s.conversation.clear()
        s.record("activation_context_reset", activation_id=s._activation_id,
                 protocol=PROTOCOL, cleared_history_entries=entries,
                 cleared_history_images=images, cleared_chat_entries=chat_entries,
                 persistent_memory_preserved=True, public_request_count=self.request_count)
