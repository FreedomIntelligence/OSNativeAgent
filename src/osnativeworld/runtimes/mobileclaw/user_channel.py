"""Explicit, task-independent documentation of the public chat extension."""
from __future__ import annotations

import hashlib


USER_CHANNEL_PROTOCOL = "mobileclaw.public_user_channel_instructions.v1"
USER_CHANNEL_INSTRUCTIONS = """
## Registered public user-channel APIs
These interface definitions apply in Normal Task Execution, Handle Message,
and Conclude Task modes, including when the mode policy says to send a reply.
- `agent.send_message(message, receiver='benchmark_user', channel='benchmark_user')`:
  deliver a nonempty text message, such as an acknowledgement, progress update,
  or result. Returns a delivery receipt only. It does not request a user answer;
  putting a question in its text does not start a user-reply interaction.
- `agent.ask_user(question)`: ask the benchmark user for missing information,
  clarification, or a decision. Accepts one nonempty text question and returns
  the actual user's reply. That reply is captured in the action history for the
  next step. Use this API when a user answer is needed; do not send the same
  question through both APIs or invent an answer.
Both APIs are available in all three task modes and each is one `agent.*` call.
Other recipients and business-app messages use the phone GUI. A chat answer
does not execute or replace the phone's final payment-confirmation interaction.
Do not repeatedly delegate the same GUI goal without new evidence or a materially
different next action; use the latest returned result to decide whether to
continue, report a blocker, or move on.
"""


def user_channel_contract():
    return {"protocol": USER_CHANNEL_PROTOCOL,
            "instructions_sha256": hashlib.sha256(USER_CHANNEL_INSTRUCTIONS.encode()).hexdigest(),
            "scope": "task_step_all_modes",
            "send_message": "delivery_receipt_only_no_user_reply_request",
            "ask_user": "common_user_reply_returned_in_action_history",
            "automatic_question_reclassification": False}


def prepare_user_channel_request(messages):
    """Add the registered interface beside actions, outside profile/Memory data."""
    content = messages[0].get("content") if messages else None
    prompt = (content[0].get("text", "") if isinstance(content, list) and content
              and isinstance(content[0], dict) else "")
    heading = "## Available Actions\n"
    if (not prompt.startswith("You are helping an agent decide the single best next step")
            or heading not in prompt.split("# The Current Task\n", 1)[0]):
        raise ValueError("MobileClaw public user-channel prompt does not match the pinned task instruction")
    updated = prompt.replace(heading, USER_CHANNEL_INSTRUCTIONS + "\n" + heading, 1)
    parts = [dict(content[0], text=updated), *content[1:]]
    return [dict(messages[0], content=parts), *messages[1:]]
