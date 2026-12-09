# Development

## Native input

The application consumes the official PeerUnlock mobile library archive pinned in flake.nix. To adopt a new release, update its download URL and SHA-256 hash.

Nix fetches and verifies the archive. Gradle consumes the supplied native libraries, generated Kotlin bindings and licensing material.

## Ordinary workflow

| Command | Result |
| --- | --- |
| `nix build` | Qualified unsigned debug APK at `result/peerunlock-debug.apk` |
| `nix flake check` | Same derivation runs host unit tests, Android lint, APK assembly and native payload checks |
| `nix develop` | Interactive Android environment, also available through direnv |
| `nix run .#install` | Signs a temporary APK with the local Android debug key and installs it with adb |
| `nix run .#agent` | Starts the dedicated coding jail from this checkout on x86_64 Linux |

Nix supplies Gradle 8.14.8, JDK 17, SDK Platform 35, Build Tools 35.0.0 and platform-tools 37.0.3. Using this SDK requires acceptance of its license. The build uses the Nixpkgs Gradle dependency cache. The shell and jail expose the same pinned Maven artifacts for targeted commands such as `gradle --offline testDebugUnitTest`. After changing dependencies or tooling, the maintainer can run `nix run .#update-deps` from the repository root, review `package-deps.json`, then run the root check.

The installer uses `debug.keystore` in `ANDROID_USER_HOME` (defaults to `~/.android`) and creates the standard debug key on first use. Set `ANDROID_SERIAL` to choose between attached devices. A signing mismatch fails the update and preserves app data.

## Agent and qualification

The Linux launcher uses the PeerUnlock jailed-agents tooling. The jail mounts the current Android worktree, the pinned archive and build dependencies, plus a dedicated Codex profile and Gradle caches under `~/.local/share/peerunlock-android-agent/`. For a new profile, run `nix run .#agent -- login --device-auth`. Pasta supplies outbound networking in a separate namespace with host loopback and port forwarding disabled. USB devices, host adb keys, signing credentials and the Nix daemon stay outside. Keep any private credentials outside the checkout. The launcher requires unprivileged user namespaces and working pasta networking on the host.

Select qualification by change. Use the flake check for application and build changes. For changes to persistence, the maintainer can run `gradle connectedDebugAndroidTest` in the development shell on a disposable installation. Exercise affected lifecycle, connectivity or unlock behavior against the disposable lab. For documentation alone, check the affected commands and run `git diff --check`.

At baseline `59284035331e917cefe43f27142cb3f129c0e034`, the maintainer performed authenticated Status and remote LUKS unlock from a physical Android phone over both local Wi-Fi and cellular connectivity against the disposable PeerUnlock lab. The selected transport path is unspecified in that evidence.

## Secret handling

Keep the masked passphrase field unsaved and screenshot-protected. The app disables field clipboard actions, autofill and undo, requests private IME handling, and wipes its mutable encoding buffers after the native binding copies the bytes. Android, input methods, the managed runtime and native libraries can retain temporary copies. Clearing editable text cannot guarantee erasure of its backing storage.
