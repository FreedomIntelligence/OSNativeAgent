"""Declared node-reference shorthand for upstream point-coordinate gestures."""
from __future__ import annotations

import json

NODE_CLICK_PROTOCOL = "mobileclaw.public_node_coordinate_click.v2"
NODE_CLICK_PROMPT = '''MobileClaw public UI node-coordinate extension:
For a target identified in the CURRENT screenshot and UI tree, prefer
Action: {"action_type":"click","tree_id":"<current tree_id>","node_id":<integer id>}
The same node format supports "long_press" and "double_tap": change action_type and
keep tree_id and node_id. The adapter passes the center of that node's clipped bounds
to the original controller, preserving the chosen action (long_press stays a long
press, with the controller's default duration). Copy tree_id and node_id from the
current tree; IDs from older observations
are invalid. Choose the node yourself; the adapter does not choose a parent or another
target. Do not include coordinate/x/y with node_id. Ordinary coordinate clicks remain
available for targets absent from the tree. Other actions keep their original format.
The node is rechecked before the gesture; if it changed, no input is sent and you receive
an error with the next observation. A successful dispatch does not prove task success.'''


class NodeClickError(ValueError):
    """Invalid or stale node reference; no device input has been sent."""


def resolve_node_click(action, tree):
    kind = action.get("action_type")
    if kind not in {"click", "long_press", "double_tap"}:
        raise NodeClickError("node_id supports click, long_press and double_tap only")
    if set(action) != {"action_type", "tree_id", "node_id"}:
        raise NodeClickError("node click requires only action_type, tree_id and node_id")
    if not tree or tree.get("available") is not True:
        raise NodeClickError("current UI tree is unavailable")
    if not tree.get("tree_id") or action["tree_id"] != tree["tree_id"]:
        raise NodeClickError("tree_id does not match the current observation")
    if type(action["node_id"]) is not int:
        raise NodeClickError("node_id must be an integer from the current tree")
    nodes = [n for n in tree["nodes"] if n["id"] == action["node_id"]]
    if len(nodes) != 1:
        raise NodeClickError("node_id is not present in the current visible tree")
    node = nodes[0]
    if node.get("enabled") is False:
        raise NodeClickError("selected node is disabled")
    left, top, right, bottom = node["bounds"]
    if not (0 <= left < right <= tree["width"] and 0 <= top < bottom <= tree["height"]):
        raise NodeClickError("selected node has no valid visible bounds")
    return {"action_type": kind, "coordinate": [(left + right) / 2, (top + bottom) / 2]}, node


def verify_node_unchanged(node, original_tree, fresh_tree):
    if (fresh_tree.get("available") is not True
            or any(fresh_tree.get(k) != original_tree.get(k) for k in ("width", "height"))):
        raise NodeClickError("cannot recheck the current node before clicking")
    # Ignore observation-local IDs and focus/caret state. Never relocate a moved
    # node or substitute another control; a changed target needs a new decision.
    keys = ("bounds", "package", "resource-id", "class", "text", "content-desc",
            "enabled", "clickable", "checkable", "checked", "selected", "password")
    def identity(n):
        return {k: n[k] for k in keys if k in n}
    matches = [n for n in fresh_tree["nodes"] if identity(n) == identity(node)]
    if len(matches) != 1:
        raise NodeClickError("selected node changed, disappeared or is ambiguous; no tap sent")


def replace_response_action(response, action):
    return response.rsplit("Action:", 1)[0] + "Action: " + json.dumps(action, ensure_ascii=False)
