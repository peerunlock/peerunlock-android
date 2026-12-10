# Android releases

## Routine release

From the checkout root on the release workstation, set the version and review the prepared changes in Fish.

```fish
set version 0.1.0  # Replace with the release version.
git fetch origin --tags
and nix run .#prepare-release -- "$version"
and git diff -- VERSION VERSION_CODE
```

Commit and push the reviewed changes to `main` through the usual workflow. Use your external keystore path below. Start with private storage disconnected. When the signer prompts for the password, attach the storage and enter the password at the hidden prompt.

```fish
nix run .#release-tag -- "$version"
and env PEERUNLOCK_KEYSTORE=/absolute/private/path/peerunlock-production/release.p12 nix run .#release -- "$version"
```

After `release` succeeds, disconnect private storage and publish.

```fish
nix run .#publish -- "$version"
```

## One-time setup

Use a trusted x86_64-linux workstation with unprivileged user and network namespaces, a complete checkout with the official repository as `origin`, and authenticated Git and GitHub CLI sessions. Immutable releases must be enabled for `peerunlock/peerunlock-android`, and the existing GitHub CLI session must be able to read that setting. Use one publisher per release. [GitHub immutable-releases API](https://docs.github.com/en/rest/repos/repos#check-if-immutable-releases-are-enabled-for-a-repository)

Keep the production keystore and its credentials on maintainer-controlled storage outside the checkout, development jail, Nix store, build inputs and CI. The flake supplies Android build tools 35.0.0 and JDK 17. The enrollment and standalone signing examples use a POSIX shell.

### One-time enrollment

For first enrollment, use a private terminal and a new directory on encrypted storage. Choose a strong, unique password at the prompts. These commands intentionally stop if the identity directory already exists. Substitute your private storage path before running them.

```sh
(
  set -eu
  umask 077
  identity=/absolute/private/path/peerunlock-production
  mkdir -m 700 "$identity"
  keytool -genkeypair -storetype PKCS12 -keystore "$identity/release.p12" \
    -alias peerunlock-release -keyalg RSA -keysize 4096 -sigalg SHA256withRSA \
    -validity 12000 -dname 'CN=PeerUnlock Android Release'
)
```

Use JDK 17 for enrollment. Keep at least two encrypted backups in separate controlled locations and store the password separately. Restore a backup to private storage, inspect its certificate with `keytool -list -v`, and confirm the alias and SHA-256 fingerprint. Retain the identity for future Android updates.

```sh
keytool -list -v -storetype PKCS12 -alias peerunlock-release \
  -keystore /absolute/private/restore-test/release.p12
```

From the checkout, export the public certificate and pin its DER SHA-256. Verify the printed digest against the SHA-256 fingerprint from the restored backup (ignore case and colon separators). Review and commit **only** the two public enrollment files. Nix uses the tracked files from the signing-tool revision. Until both are present and agree, the app fails before accessing the keystore.

```sh
(
  set -euC
  key=/absolute/private/path/peerunlock-production/release.p12
  keytool -exportcert -storetype PKCS12 -keystore "$key" -alias peerunlock-release \
    > release/certificate.der
  sha256sum release/certificate.der | cut -d' ' -f1 > release/certificate.sha256
  cat release/certificate.sha256
)
```

## Troubleshooting

- **Preparation or tag push interrupted.** Repeat the same command with the same version. Preparation checks remote tags and their version codes. Tagging checks clean, synchronized `main` and the enrolled public certificate. It can push the existing annotated tag if it points to the reviewed commit.
- **CI, local build or signing interrupted.** Repeat the command-scoped `release` invocation above. The tag push starts CI. The workstation forces a local rebuild with remote builders disabled and waits up to an hour for the matching tag-triggered run. Signing proceeds after the CI bundle passes provenance and checksum checks and the two APKs match byte for byte. The signer uses a temporary home, a minimal environment and a separate network namespace.
- **Locating prepared assets.** Keep the private workstation state through publication. Under `$XDG_STATE_HOME` (default `~/.local/state`), `peerunlock-android/v<VERSION>/<COMMIT>/` contains the local build link, checked CI bundle and signed checkpoint. A retry rechecks completed checkpoints. The printed `assets/` directory holds the signed APK, unsigned APK, `SHA256SUMS` and `build.json`.
- **Publication interrupted.** Inspect the release first. If it is already published, follow the public verification procedure below. For a draft, review the uploaded files before explicitly resuming.

```fish
gh release view "v$version" --repo peerunlock/peerunlock-android --json isDraft,isImmutable,assets,url
```

```fish
nix run .#publish -- "$version" --resume-draft
```

Resumption accepts matching bytes and uploads missing files. Unexpected files or differing bytes require maintainer reconciliation. Publication rechecks the tag, CI evidence, metadata, signature and payload, downloads and compares the draft assets, then confirms immutability and the published bytes.

### Standalone signing

For standalone signing, use the exact commit and expected digest from [unsigned qualification](../CONTRIBUTING.md#unsigned-release-qualification). The APK alone cannot establish its source commit. The signer checks the supplied digest and reads the app version, versionCode and pinned mobile archive metadata from that commit in the local Git repository. The signing-tool revision can be newer than the APK source. The output directory must be new and its parent must already exist.

From the reviewed signing-tool checkout with its public enrollment committed, realize the tools **before bringing the private keystore online**. The help invocation needs only the public checkout. Then attach the private storage and run the app offline from the same unchanged checkout.

```sh
nix run --no-update-lock-file .#sign-release -- --help
```

```sh
(
  set -eu
  ci=/absolute/path/to/qualified-unsigned
  commit=$(sed -n 's/^commit=//p' "$ci/provenance.txt")
  version=$(git show "$commit:VERSION")
  apk="peerunlock-$version-unsigned.apk"
  checksum=$(awk -v file="$apk" '$2 == file {print $1}' "$ci/SHA256SUMS")
  assets="/absolute/path/to/releases/v$version"
  nix run --offline --no-update-lock-file .#sign-release -- \
    --unsigned "$ci/$apk" --unsigned-sha256 "$checksum" --source-commit "$commit" \
    --keystore /absolute/private/path/peerunlock-production/release.p12 --output-dir "$assets"
  (cd "$assets" && sha256sum -c SHA256SUMS)
)
```

Enter the PKCS#12 password at the hidden prompt. Only the local signing process opens the keystore. A private temporary copy isolates the input bytes used for verification and signing. The app verifies v2 on Android 7–8.1 and v3 for the APK's supported Android versions, checks the enrolled fingerprint for both, and compares every ZIP member name and uncompressed content digest. The v2/v3 signing block lives outside the ZIP members. The app rechecks the original APK hash before writing the assets.

The output contains `peerunlock-android-v<VERSION>.apk`, `SHA256SUMS` covering the APK and `build.json`, and `build.json` recording the two APK hashes, certificate hash, source commit, app versions and qualified mobile archive version and SHA-256. The higher-level `release` command performs independent comparison and extends these assets for publication.

### Disposable signing test

Supply a qualified unsigned APK and its full source commit. With Python 3.11+, OpenSSL, Git, coreutils, unzip, the JDK and SDK available, run the following from the checkout. The test makes its own password and temporary 4096-bit key and removes all temporary assets.

```sh
python3 -B tools/test-sign-release.py /absolute/path/to/qualified-unsigned.apk FULL_SOURCE_COMMIT -v
```

## Public verification

Use a POSIX shell for the following commands. Download the release into a new directory. From a checkout of the official repository, compare its tag and commit with `release_tag` and `source_commit` in `build.json`. Open `ci_run_url` and check the repository, **Unsigned Android release** workflow, tag push, commit, run ID, attempt and successful conclusion.

```sh
version=0.1.0  # replace with the published version
tag="v$version"
assets=$(mktemp -d)
gh release download "$tag" --repo peerunlock/peerunlock-android --dir "$assets"
(cd "$assets" && sha256sum -c SHA256SUMS)
cat "$assets/build.json"
git fetch origin --tags
git switch --detach "$tag"
git rev-parse HEAD
```

From the clean tagged checkout on x86_64-linux, rebuild and compare the published unsigned APK. Reproducibility covers Android compilation and packaging with the pinned precompiled mobile archive. Independent Rust compilation of that archive is outside this comparison. The archive version and digest are recorded in `build.json`.

```sh
nix build --no-update-lock-file --builders '' -o result-release .#unsigned-release
nix build --no-update-lock-file --builders '' --rebuild -o result-release .#unsigned-release
cmp "result-release/peerunlock-$version-unsigned.apk" "$assets/peerunlock-android-$tag-unsigned.apk"
```

With Python 3.11+, JDK 17 and Android build tools 35.0.0 available, run the tagged verifier against both public APKs. Set `ANDROID_HOME` to the SDK directory. Compare the printed certificate digest to the release fingerprint obtained from a trusted copy of the enrolled public certificate. The verifier checks v2 and v3, the single expected signer, and matching ZIP member names, compression methods and uncompressed content hashes.

```sh
sha256sum release/certificate.der
cat release/certificate.sha256
"$ANDROID_HOME/build-tools/35.0.0/apksigner" verify --verbose --print-certs \
  "$assets/peerunlock-android-$tag.apk"
python3 - "$assets" "$tag" <<'PYTHON'
from pathlib import Path
import os, runpy, sys
verify = runpy.run_path("tools/sign-release.py")
base = Path(sys.argv[1]) / ("peerunlock-android-" + sys.argv[2])
pin = Path("release/certificate.sha256").read_text().strip()
if verify["digest"](Path("release/certificate.der")) != pin:
    sys.exit("Certificate pin mismatch")
payload = verify["inventory"](Path(str(base) + "-unsigned.apk"), unsigned=True)
verify["verify_signed"](Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0/apksigner",
                        Path(str(base) + ".apk"), pin, payload)
print("Signature, enrolled certificate and APK payload verified")
PYTHON
```
