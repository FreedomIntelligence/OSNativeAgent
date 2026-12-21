# Android Adapter

The Android Adapter provides OS integration for OS-native Agent. Its model runtime is in [runtime/](../../runtime/README.md) and can run on the host or phone.

This Adapter is released under the [MIT License](LICENSE). The Alarm, Notes and Collections environment Apps included by this Gradle build use the [DynamicWorld App Research License](../LICENSE); sharing a build does not change their licensing.

The Kotlin implementation is under `app/src/main/kotlin/org/osnative/agent/`: `monitor/` handles observations, `appfunctions/` and `systemtools/` discover capabilities, `broker/` and `security/` govern execution and authorization, `runtime/` maintains the authenticated link, and `gui/` provides Accessibility operations.

See the [architecture guide](../../docs/guide/code-map.md) and [setup guide](../../setup-osnative.md). Setup builds the Agent APK locally; startup reuses the verified build. Rebuild source changes with `bash osnative start --build-apps`.
