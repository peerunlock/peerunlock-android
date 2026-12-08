# Development and qualification

Use the Nix flake and direnv shell described in [the build instructions](README.md#build-and-install). The Gradle wrapper is the application entry point. To change tooling, update the pins together and check the resulting debug and instrumentation APKs. The maintainer owns Nix lock updates. Sandboxed application packaging through `nix build` and flake qualification through `nix flake check` are deferred until after device qualification.

```sh
./gradlew testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest
git diff --check
```

Host tests cover fresh Status gating, interrupted requests, retained pin and request bytes, single consumption, typed submission outcomes, conservative restoration and passphrase encoding. Instrumentation tests use disposable Keystore aliases and a separate database to exercise identity creation and reopening, missing or corrupt material, and server pin replacement. Agents may compile these tests. The maintainer runs them on a dedicated test device with `./gradlew connectedDebugAndroidTest`.

## First device qualification

1. Use a disposable installation and a matching, allowlisted daemon without a production disk target. Enroll its ID independently and confirm that the Android public ID survives stop, reopen and rotation. Verify the instrumented storage tests. Exercise an API 28 device or emulator when qualifying the minimum platform.
2. Check direct IP connectivity and normal discovery/relay connectivity separately. An unconfigured backend should report **Backend unavailable**. Use a controlled relay-only environment to confirm an actual relay path. A successful discovery-mode Status alone does not establish which path carried it. Exercise an incorrect pin and a revoked client.
3. Use an isolated disposable encrypted target for passphrase tests. Check a new request after an incorrect passphrase, a stale request after local console action, and an observed open mapping. Verify boot and local recovery independently.
4. Change networks, rotate and background the app at the prompt and during a submission. Verify entry is discarded, screenshot/recent previews conceal input and no submission repeats. Check the distinction between a pre-submission cancellation and a lost result after writing may have begun. Inspect the disposable target independently.
5. Record device API, ABI, source revision, archive SHA-256, routes exercised and actual outcomes before production enrollment. Keep identities, passphrases, hostnames and private addressing out of shared reports.

Keep the native archive outside Git in `vendor/`. Its notices ship under `assets/peerunlock-mobile/` in the APK. Updating it requires a reviewed archive and matching daemon. The official wrapper JAR is versioned build bootstrap code. Gradle publishes its checksum alongside the distribution checksum. [Gradle release checksums](https://gradle.org/release-checksums/)
