# Source and interface provenance

The thirteen `maps_*` and `taxi_*` function IDs and input schemas derive from
`docs/agent/skill/didi-ride-skill/references/api_references.md` at commit
`eaaaf96d4e60c073a8e4021e24301afb52c134fb`.

Map functions are provided by `com.phoneuse.mgaode`; ride functions are provided
by `com.phoneuse.mdidi`. The local implementations are deterministic benchmark
simulations. UI and AppFunctions share route and quote policies, estimate traces,
order storage and cancellation behavior.

Execution uses Android AppFunctions. Upstream API keys, MCP transport, OpenClaw
configuration, cron jobs and retry procedures are outside this implementation.
