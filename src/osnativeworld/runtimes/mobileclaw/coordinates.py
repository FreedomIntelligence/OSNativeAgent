"""Declared coordinate configuration for the pinned MobileClaw GUI prompt.

The upstream prompt requests 0–1000 on both axes, but its auto mode selects
image pixels for GPT. Select the existing normalized branch explicitly and
clarify both axes in the request. Image processing, parsing and actions remain
upstream implementations.
"""
from __future__ import annotations


COORDINATE_MODE = "scale_1000"
COORDINATE_PROTOCOL = "mobileclaw.gui_coordinates.normalized_1000.v1"
PHONE_ACCEPTANCE_PROTOCOL = "mobileclaw.native_phone_acceptance.v4"
PROMPT_RULE = "Coordinates scaled to 0-1000."
COORDINATE_GUIDANCE = (
    "\n\n## Registered phone coordinate convention\n"
    "For every coordinate argument, BOTH x and y use the range 0–1000, "
    "independently of screenshot dimensions. Top-left is (0, 0), center is "
    "(500, 500), and bottom-right is (1000, 1000). "
    "Do not return screenshot pixels or raw device pixels. If locating a "
    "point in an image of width W and height H, convert it to "
    "(1000 * pixel_x / W, 1000 * pixel_y / H). This applies to clicks, "
    "long presses and both endpoints of drags/swipes."
)


def coordinate_contract(*, clarify=True):
    return {
        "protocol": COORDINATE_PROTOCOL,
        "configuration": COORDINATE_MODE,
        "upstream_default": "auto",
        "prompt_rule": PROMPT_RULE,
        "prompt_clarification": COORDINATE_GUIDANCE if clarify else "",
        "axes": "x/1000*device_width,y/1000*device_height",
        "adaptation": ("explicit_upstream_scale_1000_with_two_axis_prompt_clarification" if clarify
                       else "explicit_upstream_scale_1000_with_unchanged_upstream_prompt"),
    }


def require_coordinate_request(messages, config):
    """Check the real generated GUI instruction before any model HTTP call.

    Inspect the first instruction block, never screenshots or task/history
    blocks, and do not infer a coordinate convention from model output values.
    """
    if config.gui_coordinate_scale_mode != COORDINATE_MODE:
        raise ValueError("MobileClaw GUI coordinate configuration drift")
    content = messages[0].get("content") if messages else None
    prompt = (content[0].get("text", "") if isinstance(content, list) and content
              and isinstance(content[0], dict) else "")
    if not prompt.startswith("You are helping control a phone device") or PROMPT_RULE not in prompt:
        raise ValueError("MobileClaw GUI coordinate prompt does not match registered contract")


def prepare_coordinate_request(messages, config, *, clarify=True):
    """Keep the upstream instruction and add a task-independent clarification."""
    require_coordinate_request(messages, config)
    if not clarify:
        return messages
    content = list(messages[0]["content"])
    content[0] = dict(content[0], text=content[0]["text"] + COORDINATE_GUIDANCE)
    return [dict(messages[0], content=content), *messages[1:]]
