# Android development boundaries

Work in the authorized Android checkout. Use the existing Compose application and the matching hash-verified native archive. The shared library owns the authenticated protocol, transport verification and transaction outcomes. Keep fresh Status, the exact pinned target and request ID, explicit single submission, phase-aware cancellation and secure input intact. Use disposable credentials for tests.

Nix provides the toolchain, including Gradle. The maintainer runs Nix builds, flake checks, dependency-lock updates, the jail launcher, adb and device qualification. Agents may use available unprivileged host tools, including the supplied Gradle for offline host tests, compilation and lint. Keep Android signing keys, private identities, user Gradle configuration, device access and unrelated checkouts outside the jail. Keep generated libraries, APKs, caches and credentials out of Git.

Select checks in proportion to the change. Register only intentionally created project files with `git add --intent-to-add -- <paths>`, run `git diff --check`, and report exactly what ran. Leave staging contents, commits, pushes, publication and physical lab operations to the maintainer. [Workflow and qualification](CONTRIBUTING.md)
