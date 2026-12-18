# Source and interface provenance

Endpoint names, input names, required fields and the `{code, message, data}`
response envelope derive from the source snapshot
`docs/agent/skill/variflight-skill` at commit
`eec3a97563381f05867f2145027a7aee66fe82bc`.

The source snapshot has no license file. This adaptation uses interface
references; upstream code and substantial prose are not copied.

`com.dynamicworld.ticketbooking` serves deterministic local data through Android
AppFunctions. Nested responses use `data.schema=local_response_v1` and derive
from canonical Room state or labeled deterministic fixtures visible in the
Ticket UI. This interface uses the local provider rather than upstream HTTP
services or configuration scripts.
