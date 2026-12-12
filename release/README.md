# Android releases

## Routine release

After qualifying the app, run this from the clean, synchronized `main` checkout on the release workstation. Replace `VERSION` with the release number.

```sh
nix run .#ship -- VERSION
```

Add `--keystore /absolute/private/path/release.p12` to select the enrolled keystore. Otherwise ship uses `PEERUNLOCK_KEYSTORE` if set, or prompts for the path. Review the version diff and type `yes` to commit the two metadata files and push main over SSH. Enter the short-lived token at the hidden prompt. After checking GitHub access and release settings, ship pushes the annotated tag and starts the independent workstation build while tag CI runs.

Attach private storage when the signer requests the keystore password at its hidden prompt. After signing, disconnect the storage, review the tag, commit, CI run and reproduced APK digest, and type `yes` to publish. Ship prints the release URL after verifying the published assets. A declined prompt leaves the preparation or verified checkpoints available for retry.

## One-time setup

Use a trusted x86_64-linux workstation with unprivileged user and network namespaces and a complete checkout with `git@github.com:peerunlock/peerunlock-android.git` as the fetch and push origin. Configure Git SSH access and commit identity, enable immutable releases for the repository, and use one publisher per release. The flake supplies GitHub CLI, Android build tools 35.0.0 and JDK 17. Keep the production keystore on maintainer-controlled storage outside the checkout, development jail, Nix store, build inputs and CI. Use the existing enrolled identity for Android updates.

### Temporary GitHub authorization

In GitHub settings, open **Developer settings → Personal access tokens → Fine-grained tokens → Generate new token**. Select **peerunlock** as resource owner, **Only select repositories → peerunlock-android**, and a short expiration covering the build and publication window. Set these repository permissions. [GitHub token settings](https://github.com/settings/personal-access-tokens/new)

| Permission | Access | Operations |
| --- | --- | --- |
| Metadata | Read | Confirm the official repository. [Repository API](https://docs.github.com/en/rest/repos/repos#get-a-repository) |
| Actions | Read | Inspect the unsigned workflow, list matching runs and download their artifacts. [Runs](https://docs.github.com/en/rest/actions/workflow-runs#list-workflow-runs-for-a-workflow) · [Artifacts](https://docs.github.com/en/rest/actions/artifacts#download-an-artifact) |
| Administration | Read | Check immutable releases before tagging and again before publication. [Immutable releases setting](https://docs.github.com/en/rest/repos/repos#check-if-immutable-releases-are-enabled-for-a-repository) |
| Contents | Read and write | Check the existing tag, inspect and create drafts, upload and download assets, and publish the verified draft. [Releases](https://docs.github.com/en/rest/releases/releases#create-a-release) · [Assets](https://docs.github.com/en/rest/releases/assets#upload-a-release-asset) |

Paste the token only at the hidden prompt. The tools supply it to GitHub CLI as a temporary `GH_TOKEN`. Keep it out of shell commands, files, Git, Nix and saved CLI configuration. Clearing the local value ends its use by ship. The token remains valid on GitHub until expiration or manual revocation in **Fine-grained tokens**.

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

Rerun `ship` with the same version after an interruption. It accepts the validated unstaged preparation, a metadata-only commit awaiting push, or the same tagged commit on synchronized main. The existing release commands are also available separately from the checkout root. Substitute the release number for `VERSION`.

```sh
nix run .#prepare-release -- VERSION
nix run .#release-tag -- VERSION
PEERUNLOCK_KEYSTORE=/absolute/private/path/release.p12 nix run .#release -- VERSION
nix run .#publish -- VERSION
```

Review, commit and push prepared metadata before standalone tagging. Tagging checks the enrolled certificate and clean, synchronized main and can retry the push of the same annotated tag. Standalone release and publish prompt for the scoped token. Release forces a local rebuild with remote builders disabled, waits for the exact successful tag run and compares the APKs byte for byte before signing in a separate network namespace.

Under `$XDG_STATE_HOME` (default `~/.local/state`), `peerunlock-android/v<VERSION>/<COMMIT>/` holds the local build, checked CI bundle, signed checkpoint and final `assets/`. Keep this private state through publication. A retry verifies completed checkpoints.

If publication stopped, inspect the release and its assets on GitHub. For an already published release, use public verification below. For an existing draft, explicitly reconcile it after inspection.

```sh
nix run .#publish -- VERSION --resume-draft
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
