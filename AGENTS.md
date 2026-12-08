# Development guidance

Work in this Android checkout. Keep the application a single Kotlin/Compose project consuming the pinned local archive with standard Gradle source sets. Authentication, hybrid transport and the protocol belong to the shared client library. Keep verified pins, request binding, typed cancellation and single submission intact. Never export private seeds, save passphrases or surface secret-bearing diagnostics.

Use the Gradle wrapper. Agents may run available unprivileged host builds, JVM tests and static checks. The maintainer executes Nix, updates the lock when needed, and runs device or privileged qualification. Use disposable identities and dedicated test targets. Follow [the contributor workflow](CONTRIBUTING.md).

Keep generated bindings, libraries, APKs, local configuration and credentials outside Git. Register intentionally created source files with `git add --intent-to-add -- <paths>`. Run `git diff --check` and report exactly which checks ran. Leave commits, pushes, remote repository creation and release publication to the maintainer unless explicitly authorized.
