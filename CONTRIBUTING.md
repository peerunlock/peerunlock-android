# Development

Run these commands from the checkout root.

## Standard Gradle build

Use JDK 17, Gradle 8.14.8 and an Android SDK with platform 35 and build tools 35.0.0. Set `ANDROID_HOME` to the SDK directory. The following command builds the unsigned APK and runs the host checks.

```sh
gradle assembleDebug testDebugUnitTest lintDebug
```

The APK is at `build/outputs/apk/debug/peerunlock-android-debug-unsigned.apk`. On the first build, Gradle resolves Maven dependencies from Google Maven and Maven Central and downloads the mobile archive from the official PeerUnlock GitHub release. Subsequent builds can use `--offline` once the current environment's Gradle cache contains the required dependencies.

## Nix build

| Command | Purpose |
| --- | --- |
| `nix build` | Build the unsigned APK at `result/peerunlock-debug.apk`. |
| `nix build .#unsigned-release` | Qualify and build the unsigned release APK at `result/peerunlock-<VERSION>-unsigned.apk`. |
| `nix flake check` | Run host unit tests and Android lint, and check the native libraries and notices in the APK. |
| `nix develop` | Open a shell with Gradle, JDK 17 and the Android SDK. The supplied `.envrc` also supports direnv. |
| `nix run .#update-deps` | Regenerate `package-deps.json` after a Gradle dependency, mobile archive or tooling change. |
| `nix run .#install` | Build, sign locally and install on the selected adb device. Set `ANDROID_SERIAL` to select among devices. |
| `nix run .#test-device` | Install the development app and test APK as updates and run the Android instrumentation suite. |
| `nix run ./tools/agents` | Launch the upstream coding jail for this checkout on x86_64 Linux. |

The Nix package and checks replay the Nixpkgs Gradle MITM cache, with artifact hashes pinned in `package-deps.json`. An ordinary Gradle invocation, including one in `nix develop`, uses Gradle's repository and cache settings independently of that manifest.

## Unsigned release qualification

Use the [ship command](release/README.md#routine-release) to prepare `VERSION` and `VERSION_CODE`. Both Gradle variants use these files. Nix uses the same version for the package and release filename. The default package and installer still build the debug variant.

Ordinary CI runs `nix flake check --no-update-lock-file -L` for pushes and pull requests to main and on manual dispatch. The separate unsigned-release workflow produces the independent release artifact.

When the build dependencies change, regenerate the Gradle cache manifest for both variants and review the result. Run the checks on the reviewed source.

```sh
nix run .#update-deps
git diff -- package-deps.json
nix flake check --no-update-lock-file --print-build-logs
```

To qualify a candidate before tagging, open **Actions → Unsigned Android release → Run workflow**, select the branch whose tip is the candidate commit, and dispatch the run. GitHub requires the dispatch-enabled workflow on the default branch. Copy the full commit SHA from the run and confirm it matches the intended candidate. CI checks out that exact SHA and reads its `VERSION`. A later tag push also requires the tag to equal `v<VERSION>`. [GitHub manual workflow instructions](https://docs.github.com/en/actions/how-tos/manage-workflow-runs/manually-run-a-workflow)

Both triggers build `packages.x86_64-linux.unsigned-release`. The release check (`checks.x86_64-linux.unsigned-release`) points to that same derivation. It runs release unit tests, lint and APK inspection before installing the verified file. The workflow artifact `qualified-unsigned` contains the APK, `SHA256SUMS` and `provenance.txt`.

On the maintainer's x86_64-linux builder, start the local build in parallel with CI from a clean checkout. Set `commit` to the full SHA from the run. The second build forces local execution even when the output already exists. A rebuild difference fails the command.

```sh
commit=FULL_SHA_FROM_THE_RUN
(
  set -e
  test -z "$(git status --porcelain)"
  git switch --detach "$commit"
  test "$(git rev-parse HEAD)" = "$commit"
  nix build --no-update-lock-file --print-build-logs -o result-release .#unsigned-release
  nix build --no-update-lock-file --print-build-logs --rebuild -o result-release .#unsigned-release
)
```

Download `qualified-unsigned` from that run and extract it outside the checkout. Set `ci` to its absolute path and run these checks from the same checkout. Compare the recorded commit with local HEAD and compare the APK bytes directly.

```sh
ci=/absolute/path/to/qualified-unsigned
apk="peerunlock-$(cat VERSION)-unsigned.apk"
grep -Fx "commit=$(git rev-parse HEAD)" "$ci/provenance.txt"
(cd "$ci" && sha256sum -c SHA256SUMS)
sha256sum "result-release/$apk" "$ci/$apk"
cmp "result-release/$apk" "$ci/$apk"
```

Keep both original APKs if the comparison fails. Compare ZIP entry order, timestamps and sizes with `zipinfo -l` and inspect differing members before signing.

## Launcher artwork

The [main PeerUnlock repository](https://github.com/peerunlock/peerunlock) owns the canonical branding in `design/icons/`. The Android resources were imported from [commit `be707c8bfe349f9f852ee1bf91ed800aa077decb`](https://github.com/peerunlock/peerunlock/tree/be707c8bfe349f9f852ee1bf91ed800aa077decb/design/icons/android/res).

For an update, check out upstream `main` in a temporary directory and record its full commit here. Copy the contents of `design/icons/android/res/` byte for byte into `src/main/res/`, preserving resource directories and filenames. Remove any superseded launcher files, compare the imported files with the recorded commit, and inspect the manifest and launcher resources in both assembled APKs.

## Native library

To adopt a compatible PeerUnlock release, verify the published Android archive against the tagged release’s `SHA256SUMS` and check its `build.json` revision. Update the `mobileArchive` version and `mobileSha256` in `build.gradle.kts` together. Run `gradle clean unpackMobile` to remove any read-only outputs from the previous archive and verify the new input before extraction. Run `nix run .#update-deps` and review the manifest diff. Check that the archive entry uses the versioned GitHub release URL. Compare its captured SHA-256 (base64 after `sha256-`) with the checksum for the same Android archive in the release's `SHA256SUMS` (hex). Run `nix build` and `nix flake check`. Gradle's `unpackMobile` task supplies the Kotlin bindings, JNI libraries and license notices used in the APK.

## Development signing

The installer keeps its keystore at `${XDG_DATA_HOME:-$HOME/.local/share}/peerunlock-android/debug.keystore` on the maintainer’s machine. On first use it creates the key with `keytool`. Each install signs a temporary copy of the APK with `apksigner` and runs `adb install -r`. Back up the keystore privately for use after a machine change.

**For an existing installation**, copy the keystore that signed the installed APK to that path before the first update, with file mode `0600`. The previous installer used `${ANDROID_USER_HOME:-$HOME/.android}/debug.keystore` with alias `androiddebugkey` and the standard Android debug passwords. This preserves the certificate for future updates.

Android rejects updates signed with a different certificate. If that happens, leave the app installed and restore the matching key before retrying. Uninstalling or clearing data loses the enrolled identity.

## Instrumentation on an enrolled device

**Never run Gradle connected-device tasks such as `connectedDebugAndroidTest` or `connectedAndroidTest` on an enrolled device.** They can uninstall PeerUnlock and erase its enrolled identity and saved servers.

Run `nix run .#test-device` for the full suite. Keep the phone unlocked with the display on and the test window unobstructed throughout the run. The gesture tests need continuing Compose frames to observe the pull indicator hiding, the row action changing and the progress ring resetting.

If multiple devices are connected, set `ANDROID_SERIAL` to the target serial. To run one class, pass its fully qualified name.

```sh
ANDROID_SERIAL=DEVICE_SERIAL nix run .#test-device -- org.peerunlock.android.StatusCancellationTest
```

For the one-time biometric device checks, see the [Review 47B handoff](review/47A-biometric-unlocking.md#review-47b-handoff).

## Local release signing

Follow the [maintainer workflow](release/README.md#routine-release) for version preparation, tagging, local reproduction, signing and publication. The release guide also covers public verification and disposable signing tests.
