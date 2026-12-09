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
| `nix flake check` | Run host unit tests and Android lint, and check the native libraries and notices in the APK. |
| `nix develop` | Open a shell with Gradle, JDK 17 and the Android SDK. The supplied `.envrc` also supports direnv. |
| `nix run .#update-deps` | Regenerate `package-deps.json` after a Gradle dependency, mobile archive or tooling change. |
| `nix run .#install` | Build, sign locally and install on the selected adb device. Set `ANDROID_SERIAL` to select among devices. |
| `nix run ./tools/agents` | Launch the upstream coding jail for this checkout on x86_64 Linux. |

The Nix package and checks replay the Nixpkgs Gradle MITM cache, with artifact hashes pinned in `package-deps.json`. An ordinary Gradle invocation, including one in `nix develop`, uses Gradle's repository and cache settings independently of that manifest.

## Native library

To adopt a compatible PeerUnlock release, change the `mobileArchive` dependency version in `build.gradle.kts`. Run `nix run .#update-deps` and review the manifest diff. Check that the archive entry uses the versioned GitHub release URL. Compare its captured SHA-256 (base64 after `sha256-`) with the checksum for the same Android archive in the release's `SHA256SUMS` (hex). Run `nix build` and `nix flake check`. Gradle's `unpackMobile` task supplies the Kotlin bindings, JNI libraries and license notices used in the APK.

## Development signing

The installer keeps its keystore at `${XDG_DATA_HOME:-$HOME/.local/share}/peerunlock-android/debug.keystore` on the maintainer’s machine. On first use it creates the key with `keytool`. Each install signs a temporary copy of the APK with `apksigner` and runs `adb install -r`. Back up the keystore privately for use after a machine change.

**For an existing installation**, copy the keystore that signed the installed APK to that path before the first update, with file mode `0600`. The previous installer used `${ANDROID_USER_HOME:-$HOME/.android}/debug.keystore` with alias `androiddebugkey` and the standard Android debug passwords. This preserves the certificate for future updates.

Android rejects updates signed with a different certificate. If that happens, leave the app installed and restore the matching key before retrying. Uninstalling or clearing data loses the enrolled identity.
