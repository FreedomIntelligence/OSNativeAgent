# Android package identities

The phone profile contains 18 benchmark Apps plus OS-native Agent:

- 17 App/Agent APKs are built locally from the source under `apps/`, including four modified PhoneWorld Apps (`mqq`, `mdidi`, `mweibo`, `mgaode`).
- Files and Photos come from the Android system image.
- The additional Email App is built and installed alongside this profile; it is outside the 18-App benchmark roster.

APK binaries are ignored local artifacts and are not tracked in Git. [manifest.json](manifest.json) records reference package identities and SHA-256 values; [additional-apps.json](additional-apps.json) declares the additional Email App. Locally compiled APK hashes may differ from the recorded reference artifacts.

`bash osnative setup` builds missing APKs from source. `bash osnative start` verifies and reuses Gradle outputs, building missing Apps when needed. After changing source, use `bash osnative start --build-apps` to rebuild and install. To prepare local artifacts without a device or model, load the setup environment and run:

```bash
source "${OSNATIVE_SETUP_DIR:-$HOME/.local/share/osnative}/env.sh"
python3 scripts/prepare_phone_artifacts.py
```

`--validation audit` requires the registered reference APKs and retains strict identity checks; a fresh source build does not reproduce those bytes automatically.

Original environment Apps follow the [DynamicWorld App Research License](../apps/LICENSE); the four PhoneWorld-derived Apps retain the [PhoneWorld Research License](../apps/mqq/LICENSE). Both research licenses require separate written permission for redistribution of compiled research APKs. The Agent Adapter remains [MIT](../apps/osagent/LICENSE).
