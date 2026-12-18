# Android components

`osagent/` is the **OS-native Android Adapter**. The other App modules provide the controlled environment: UI, business state, notifications and public capabilities.

Install through `bash osnative setup` and `bash osnative start`. Setup builds APKs locally from source; startup verifies and reuses those outputs, building missing Apps when needed. APK binaries are excluded from Git. [apks/](../apks/README.md) records reference identities and additional App metadata. Use `bash osnative start --build-apps` after changing App source.

Notes, Alarm and Collections share the OS-agent Gradle build while retaining separate App ownership and licensing.

The [App integration guide](../docs/guide/integration.md) covers registration, capabilities and rebuilding. World reset and readback belong to the evaluator. App business behavior is shared across the Agents being evaluated.

## Licensing

| Components | License |
| --- | --- |
| Original environment Apps: `alarm`, `calendar`, `collections`, `email`, `fooddelivery`, `gallery`, `healthmanager`, `hotelbooking`, `notes`, `payment`, `shopping`, `smarthome`, `sms`, `ticketbooking`; the `bundles/email-demo` environment sample | [DynamicWorld App Research License](LICENSE): non-commercial academic research only |
| PhoneWorld-derived Apps: `mqq`, `mdidi`, `mweibo`, `mgaode` | Their retained [PhoneWorld Research License](mqq/LICENSE), provenance, trademark and takedown notices |
| Agent adapters: `osagent`, `mobileclawnotifications` | [MIT](osagent/LICENSE) |
| Shared infrastructure: `designsystem`, `dynamicworld`, `paymentprotocol`, `pricealerts`, `search`, `systemstate`, `shared-appfunction-assets`, `shared-appfunction-src`; integration schemas in `contracts` | [MIT](../LICENSE) |

Each original environment App and the Email environment sample carry a copy of the research license. You may modify their source, build APKs locally, and publish source forks for non-commercial academic research while retaining licenses and attribution and identifying modifications. Publications using these environments must cite the OS-native Agent / DynamicWorld work. Commercial use and redistribution of compiled research APKs require separate written permission; moving an APK to a release, mirror, or private shared repository does not change that requirement.

Four modified Apps derive from [PhoneWorld](https://github.com/EthanLeo-LYX/PhoneWorld) and retain their upstream notices. The DynamicWorld license does not replace or relax PhoneWorld's terms. Android system-image Apps such as Files and Photos, third-party dependencies, build tools, and independently licensed media remain under their respective terms.

The source and APIs of shared libraries remain MIT when used independently. Their inclusion in an environment App does not remove that App's research-only restrictions. The Android Agent and environment Apps have separate licenses even when they are built by the same Gradle project.
