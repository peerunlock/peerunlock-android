# Development

Run these commands from the checkout root.

| Command | Purpose |
| --- | --- |
| `nix build` | Build the unsigned APK at `result/peerunlock-debug.apk`. |
| `nix flake check` | Run host unit tests and Android lint, and check the native libraries and notices in the APK. |
| `nix develop` | Open a shell with Gradle, JDK 17, the Android SDK and the mobile archive. The supplied `.envrc` also supports direnv. |
| `nix run .#update-deps` | Regenerate `package-deps.json` after a Maven dependency or tooling change. Review the diff and run the flake check. |
| `nix run .#install` | Build, sign locally and install on the selected adb device. Set `ANDROID_SERIAL` to select among devices. |
| `nix run ./tools/agents` | Launch the upstream coding jail for this checkout on x86_64 Linux. |

The package and checks replay the Nixpkgs Gradle MITM cache. Interactive Gradle uses Google Maven and Maven Central. Offline commands need a populated Gradle cache in the current environment.

## Native library

To adopt a compatible PeerUnlock release, update the official archive URL and SHA-256 in the root flake’s `fetchurl`. Nix verifies the download and sets `PEERUNLOCK_MOBILE_ARCHIVE`. Gradle packages its Kotlin bindings, native libraries and license notices.

## Development signing

The installer keeps its keystore at `${XDG_DATA_HOME:-$HOME/.local/share}/peerunlock-android/debug.keystore` on the maintainer’s machine. On first use it creates the key with `keytool`. Each install signs a temporary copy of the APK with `apksigner` and runs `adb install -r`. Back up the keystore privately for use after a machine change.

**For an existing installation**, copy the keystore that signed the installed APK to that path before the first update, with file mode `0600`. The previous installer used `${ANDROID_USER_HOME:-$HOME/.android}/debug.keystore` with alias `androiddebugkey` and the standard Android debug passwords. This preserves the certificate for future updates.

Android rejects updates signed with a different certificate. If that happens, leave the app installed and restore the matching key before retrying. Uninstalling or clearing data loses the enrolled identity.
