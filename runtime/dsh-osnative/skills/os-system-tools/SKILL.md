---
name: os-system-tools
description: Use Android OS-owned alarms, calendar, collections, contacts, phone, SMS, files, notes, and photos through the frozen OS device-tool broker. Use for system data and device actions, not third-party business workflows.
metadata:
  osnative-contract: tool-contract.json
  osnative-contract-version: "2.2.0"
---

# OS system tools

Use the Android OS broker as the authority. This Skill provides routing only; it does not own permissions, data, or execution.

For ongoing message conditions, use the `event-monitoring` Skill. Incoming Messages notifications are published by `com.dynamicworld.sms`; read message history through `search_message` to check sender, content and timing. Notifications from a different App do not cover incoming Messages, and notification previews are not a substitute for the latest relevant conversation.

## Stable entry contract

A compatible harness exposes the eight entries below either as direct tools or through a generic capability caller such as `os_call`. In OS-native DeepSeek Harness, all eight are stable core tools so activating this Skill does not rewrite the request's system-tool header.

| Domain | Direct getter | Exact fallback capability ID |
|---|---|---|
| Alarms | `get_alarm_tool_schema` | `os.device_tools.get_alarm_tool_schema.v1` |
| Calendar | `get_calendar_tool_schema` | `os.device_tools.get_calendar_tool_schema.v1` |
| Collections | `get_collection_tool_schema` | `os.device_tools.get_collection_tool_schema.v1` |
| Contacts, phone, SMS | `get_contact_tool_schema` | `os.device_tools.get_contact_tool_schema.v1` |
| Files | `get_device_file_tool_schema` | `os.device_tools.get_device_file_tool_schema.v1` |
| Notes | `get_note_tool_schema` | `os.device_tools.get_note_tool_schema.v1` |
| Photos | `get_photo_tool_schema` | `os.device_tools.get_photo_tool_schema.v1` |
| Dispatch | `call_device_tool` | `os.device_tools.call_device_tool.v1` |

## Workflow

1. Select the domain getter from the table. Call the direct getter with `{}` when visible; otherwise call its exact fallback capability ID through the harness's generic capability caller with `{}`. Do not search for or synthesize an entry ID.
2. Read the returned child names and parameter schemas. Reuse that getter result for later calls in the same Session while it remains in context; do not fetch the same unchanged schema before every action.
3. Call the direct `call_device_tool` when visible. Otherwise call `os.device_tools.call_device_tool.v1` through the generic caller. In either route, pass exactly `{"toolName":"<child-name>","arguments":{...}}` using fields from the getter result.
4. Never treat a child name such as `send_message` as a capability ID. All 24 children execute through the dispatcher.
5. If an operation or field is absent from a system-domain getter, do not invent it. First look for a distinct installed-App capability through capability discovery; use that App's GUI as a fallback when the needed operation is unsupported, unavailable, or requires a visible UI interaction. Calendar is deliberately complete at the OS facade level: its provider AppFunctions are internal implementation details and are not a second model-visible route.
6. Trust the outer broker `status` first. Only `success` means Android produced `data.details`. Treat `retErrCode=-101` as an empty query or not-found result, never as a successful write.

The getter groups are:

- alarm: `create_alarm`, `search_alarm`, `modify_alarm`, `delete_alarm`
- calendar: `create_calendar_event`, `search_calendar_event`, `modify_calendar_event`, `delete_calendar_event`
- collection: `add_collection`, `query_collection`, `delete_collection`
- contact/communication: `search_contact`, `call_phone`, `search_message`, `send_message`
- file: `search_file`, `upload_file`, `save_file_to_file_manager`
- note: `create_note`, `search_notes`, `modify_note`
- photo: `search_photo`, `upload_photo`, `save_photo_to_gallery`

## Safety and truthfulness

Phone calls and SMS sends require Android permission and, under the device's confirmation policy, may also require a trusted on-device confirmation. Never retry either action after an unknown outcome without reconciling it. Calendar mutations are reversible and use a runtime-generated, stable operation id through the hidden Calendar AppFunction; do not issue a new mutation call after an unknown outcome—query current Calendar state first. Contacts, SMS, files, and photos may return `user_action_required` when Android permission or a user grant is absent.

`upload_file` and `upload_photo` create real Session-bound OS artifact URLs (`osa-artifact://...`); they do not claim a public-cloud upload. A third-party service may receive bytes only through a separately authorized connector added later. File/photo saves must contain actual downloaded or artifact bytes before success is reported.

For Calendar times, resolve the intended local date from the current phone clock and the owner's latest request. Use `os_parse_datetime` with an explicit ISO datetime and offset to obtain epoch milliseconds; do not calculate an epoch from memory. After create/update, query the same event and check its local date, start/end, location and version against the request. A successful write can still contain a wrong date.

`search_file` searches mounted shared storage directly when the owner has enabled Android All files access, including unindexed Downloads/Documents files. Without that permission it queries App-visible MediaStore. Existing persisted document grants are also searched. Read `access` and `coverage` for actual sources, roots, exclusions, truncation and failures; an empty limited result does not establish device-wide absence. App-private storage, Android/data and Android/obb remain excluded. Search is a text match on metadata, not file contents or structured query syntax.

Use the observed shared `file://` or readable `content://` URI directly with `save_file_to_file_manager`; `upload_file` is optional. Ordinary shared PDFs do not need individual selection when All files access is enabled. `SHARED_STORAGE_ACCESS_REQUIRED` means the owner must enable Files access in Agent permissions / Android settings, or choose a document through `system_file_pick`. That picker remains useful for individually granted or provider-only documents; it is not a substitute for Agent search. If the required operation is outside available capabilities, use normal Files or source-App GUI. Verify the actual saved result before reporting completion. Broad technical access does not expand the delegation's purpose, recipients, time or permitted disclosures.

Filename/metadata visibility and content access are separate: `access.content_read=not_checked` means bytes have not yet been opened. All file reads and file-backed artifact reads recheck the live Android permission. `OUTSIDE_SHARED_STORAGE` rejects private paths; do not retry them or infer private filenames from evaluator state. `DOCUMENT_READ_GRANT_REQUIRED` means a provider denied an observed URI, not that the file is absent: All files access does not itself create a SAF URI grant. Explain the document and purpose if selection is needed. Text can clarify or consent; Android settings or actual document selection establish the respective system access. Do not repeatedly request selection after cancellation.

For before/after photos, preserve the capture time, source and correspondence of each image. Recall prior images together when needed, state what is obscured, and update only the parts the new view establishes. Similar filenames or screen order do not establish chronology.

Alarm, Notes, and Collections are owned by their installed launcher-visible OS Apps. Each App's UI, binding, and AppFunctions share one canonical domain store. Calendar CRUD is owned by the launcher-visible `com.dynamicworld.calendar` App: the model sees only the OS Calendar children, while the runtime uses a closed package/function mapping into Android AppFunctionManagerService; the AppFunction, UI, Room state, idempotency ledger, and CalendarContract read projection remain coherent. Messages history and sending are owned by the existing launcher-visible `com.dynamicworld.sms` Messages App and use its exported provider binding; its Contacts surface reads Android `ContactsContract` directly. Contacts and photos use Android providers; files additionally use authorized shared-storage paths. Do not substitute hard-coded samples, placeholder bytes, fake telemetry, or metadata-only photo saves.

For example, first call `get_contact_tool_schema({})`, then send through the dispatcher; Android may still ask for trusted confirmation:

```json
{"capability_id":"os.device_tools.call_device_tool.v1","arguments":{"toolName":"send_message","arguments":{"phoneNumber":"+14155550162","content":"Hello"}}}
```

On the frozen API 37 image, file UI is the official DocumentsUI and photo UI is Google Photos/system Photo Picker over MediaStore. Portable MediaStore has no reliable tag/OCR/cloud-semantic field: an unsupported semantic filter is reported as a capability limitation, not proof that no matching photo exists. Contacts appear inside Messages and remain owned by `ContactsContract`; do not look for a separate OS Contacts tool owner.

`tool-contract.json` is the adapter and verification mirror, not a task-time prompt dependency. The Android getter result is the executable child-schema authority; never infer undeclared fields from this prose.
