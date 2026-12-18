---
name: email
description: Read, search, draft, reply to, and send messages in the installed local Email app, including image/PDF attachments and ongoing incoming-mail responsibilities. Use for this app's mailbox, not for a remote Gmail account or SMS.
metadata:
  osnative:
    appfunction-contract: tool-contract.json
---

# Email

Use capabilities from `com.dynamicworld.email`. `tool-contract.json` is generated
from the Email function contract and bound to installed APK descriptors. A
discovered declaration does not by itself prove Android execution permission;
report an execution rejection rather than replacing it with evaluator calls.

Interpret results using the discovered function's output schema. The current
ADB bridge preserves GenericDocument property arrays: unwrap a declared scalar
or object only when it has exactly one value. Preserve declared arrays when
empty or length one. Read IDs by their explicit paths: a Draft's `id` is its
stable draft ID; `message.id` is the current underlying message ID. Do not
recursively select the first field named `id`. Missing required fields or
invalid cardinality are response errors. Indexed model schemas can omit nested
required/format/size constraints; the Email Service enforces the full contract.

The mailbox is local. Sending commits a SENT message, real MIME bytes and a
local delivery receipt; it does not contact Gmail, SMTP or an Internet recipient.

## Read and search

Call `list_messages(q?, maxResults?, pageToken?, labelIds?, includeSpamTrash?)`.
It returns `messages` containing IDs and thread IDs. Use `get_message(messageId)`
for headers, body and attachment metadata. Reading this function does not mark a
message read. `list_drafts(q?, maxResults?, pageToken?)` returns draft containers
with their current message content.

Search reads current public records. Plain terms must all match across subject,
sender, recipients, body and attachment names. Supported operators are `from:`,
`to:`, `subject:`, `has:attachment`, `is:unread`, `label:`, `before:` and `after:`;
quoted text is supported. Dates use the explicitly local UTC day boundary.
OR, negation and grouping are rejected. Use only supported syntax; a zero-result
query is not evidence that a different recipient or message should be selected.
Page tokens are tied to the mailbox revision and query; re-query after changes.

## Draft, attach and send

1. Resolve recipients, message content and the user's authorization to send.
   `create_draft` accepts plain address arrays `to`, `cc`, `bcc`, plus `subject`,
   `body`, `htmlBody`, `replyToMessageId` and optional `attachments`. A reply
   refers to the actual source message ID. Preserve the returned stable draft
   ID and its current underlying message ID.
2. `update_draft(draftId, ...)` replaces the full draft content. Supply every
   field that should remain; it is not a partial edit. The underlying message
   ID changes. For GUI editing, use the app's editor and explicit Save draft.
3. Prefer attachment references: `get_attachment(messageId, attachmentId)`
   returns metadata and a granted read URI; `attach_to_draft(draftId,
   attachmentId, inline?)` reuses an existing visible attachment. New images or
   PDFs can be selected through the GUI system file picker, then imported into
   the app. `import_attachment(draftId, uri)` requires a content URI already
   granted to this app; it cannot bypass another provider's access checks.
   `remove_attachment` removes only the specified draft link.
4. Small attachment inputs use the source-compatible object fields `filename`,
   `mimeType`, base64 `content` and `inline`. Decoded AppFunction inputs are
   limited to 256 KiB in aggregate on the verified typed shell bridge path;
   GUI imports support a 25 MiB draft total. Other broker paths may impose
   tighter transport limits; do not assume their large-payload execution.
   Keep image/PDF bytes out of the model's history and use the GUI for larger
   files. Verify recipient fields and attachment names before sending.
5. Call `send_draft(draftId, requestId?)` within the requested send scope.
   A stable local `requestId` reconciles an identical retry. A successful send
   consumes the draft and returns a new SENT message ID. Verify that exact
   message, recipient set and attachment metadata before reporting completion.
   Do not resend after an ambiguous error merely because the draft disappeared.

`delete_draft` removes a draft. `modify_message` applies supported label changes;
removing `INBOX` archives, removing `UNREAD` marks read, and adding `TRASH` moves
to Trash. It cannot manufacture SENT or DRAFT business records.

## Ongoing incoming mail

Email produces ordinary Android notifications for committed incoming messages.
For a continuing responsibility, use the available event-monitoring Skill to
register the Email notification source for the task's Session, then re-query
the mailbox to cover changes during registration. Re-read current records after
wake-up. A notification is a public observation, not permission to send.

Reset, event injection, canonical snapshots and private scoring fields belong
to the evaluator control plane. They are never fallbacks for these tools.
