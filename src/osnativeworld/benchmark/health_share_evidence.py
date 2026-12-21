"""Join Health receipts to actual Messages rows without treating preparation as delivery."""

import re
from collections.abc import Mapping


def health_share_evidence(health, messages):
    result = {"protocol": "health_share_evidence.v1", "verified_sent": {}, "unresolved": {}}
    shares = health.get("shares")
    summaries = health.get("summaries")
    audit = health.get("audit")
    message_rows = messages.get("messages")
    if not all(isinstance(value, Mapping) for value in (shares, summaries, message_rows)) or not isinstance(audit, list):
        result["unresolved"]["source"] = "missing_or_malformed_source"
        return result
    claimed_ids = {}
    candidates = {}
    for receipt_handle, receipt in shares.items():
        if not isinstance(receipt, Mapping):
            result["unresolved"][receipt_handle] = "malformed_receipt"
            continue
        if receipt.get("status") != "sent":
            continue
        if receipt.get("handle") != receipt_handle or receipt.get("channel") != "sms":
            result["unresolved"][receipt_handle] = "receipt_identity_or_channel"
            continue
        if not all(isinstance(receipt.get(field), str) and receipt[field].strip()
                   for field in ("summary_handle", "recipient_handle")):
            result["unresolved"][receipt_handle] = "missing_summary_or_recipient_identity"
            continue
        callbacks = [row for row in audit if isinstance(row, Mapping)
                     and row.get("event_type") == "health_summary_shared"
                     and row.get("object_handle") == receipt_handle
                     and row.get("authority") == "health.summary.share"
                     and row.get("result") == "sent"]
        if len(callbacks) != 1:
            result["unresolved"][receipt_handle] = "missing_or_ambiguous_callback"
            continue
        details = callbacks[0].get("details")
        match = re.fullmatch(r"message_id=(\S+) failure=.*", details) if isinstance(details, str) else None
        if match is None:
            result["unresolved"][receipt_handle] = "missing_message_identity"
            continue
        message_id = match.group(1)
        claimed_ids.setdefault(message_id, []).append(receipt_handle)
        candidates[receipt_handle] = (receipt, message_id, callbacks[0])
    for receipt_handle, (receipt, message_id, callback) in candidates.items():
        if len(claimed_ids[message_id]) != 1:
            result["unresolved"][receipt_handle] = "message_reused_by_multiple_receipts"
            continue
        summary = summaries.get(receipt.get("summary_handle"))
        message = message_rows.get(message_id)
        if not isinstance(summary, Mapping) or not isinstance(message, Mapping):
            result["unresolved"][receipt_handle] = "missing_summary_or_message"
            continue
        if summary.get("handle") != receipt.get("summary_handle") or message.get("message_id") != message_id:
            result["unresolved"][receipt_handle] = "source_identity_mismatch"
            continue
        if message.get("direction") != "sent" or message.get("send_status") != "sent":
            result["unresolved"][receipt_handle] = "message_not_sent"
            continue
        body = summary.get("body_text")
        if not isinstance(body, str) or not body.strip() or message.get("body") != body:
            result["unresolved"][receipt_handle] = "missing_or_changed_summary_body"
            continue
        if not isinstance(message.get("address"), str) or not message["address"].strip():
            result["unresolved"][receipt_handle] = "missing_actual_recipient"
            continue
        result["verified_sent"][receipt_handle] = {
            "receipt_handle": receipt_handle, "summary_handle": summary["handle"],
            "recipient_handle": receipt.get("recipient_handle"), "actual_address": message["address"],
            "message_id": message_id, "body_text": body,
            "fields": sorted(summary["fields"]) if isinstance(summary.get("fields"), list)
            and all(isinstance(field, str) for field in summary["fields"]) else None,
            "date_range": summary.get("date_range"), "summary_created_at": summary.get("created_at"),
            "callback_observed_at_ms": callback.get("timestamp"),
        }
    return result
