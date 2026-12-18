# Source and interface provenance

Public names and input schemas are adapted from the source reference
`docs/agent/system/system_tool_schema.md`.

The Android Adapter is the execution authority. This Skill routes calls through
the same broker contract in DeepSeek Harness or another compatible harness.
Provider identity, descriptions, storage ownership and artifact URLs use
OS-native conventions. `sourceAppBundleName` is retained as a public
compatibility argument.

Contract 2.2.0 reports file-query coverage and searches persisted document grants.
The `upload_file` and `upload_photo` functions prepare local Session references;
server uploads are outside their contract. File, gallery, phone and SMS results
come from the Android implementation. Android grants and App GUI operations use
platform permissions and behavior.
