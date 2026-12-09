# Android development boundaries

Work from the PeerUnlock Android checkout with the supplied Gradle and Android SDK. Gradle resolves the official PeerUnlock mobile archive. Keep fresh Status, the exact pinned target and request ID, explicit single submission, phase-aware cancellation and secure input intact. The native library owns the authenticated protocol, transport verification and transaction outcomes. Use disposable test credentials.

Use unprivileged host tools and select checks in proportion to the change. Gradle host tests, compilation and lint can run with `--offline` when the jail’s own dependency cache is populated. The maintainer runs Nix, regenerates the dependency manifest, launches the jail and handles signing, adb and physical devices.

Launch the jail from this checkout only. Its shared network can reach a running host adb server. Leave device operations to the maintainer. Keep signing keys, private identities, host Gradle configuration and unrelated checkouts outside the jail. Keep generated libraries, APKs, caches and credentials out of Git.

Register intentionally created project files with `git add --intent-to-add -- <paths>`, run `git diff --check` and report exactly what ran. Leave staging contents, commits, pushes and publication to the maintainer. [Development workflow](CONTRIBUTING.md)
