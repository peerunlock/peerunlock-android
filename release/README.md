# Local release signing

Run these steps on the maintainer's trusted machine. Keep the private keystore outside the checkout, jail, build inputs and CI. Only the maintainer needs the production key. The signing app consumes an existing qualified APK and uses the flake's Android build tools 35.0.0 and JDK 17.

## One-time enrollment

Use a private terminal and a new directory on encrypted storage. Choose a strong, unique password at the prompts. These commands intentionally stop if the identity directory already exists. Substitute your private storage path before running them.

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

## Sign a qualified APK

Complete the unsigned qualification in [CONTRIBUTING.md](../CONTRIBUTING.md) first. Use the commit and expected unsigned digest from that qualification. The APK alone cannot establish its source commit. The signer checks the supplied digest and reads the app version, versionCode and pinned mobile archive metadata from that commit in the local Git repository. The signing-tool revision can be newer than the APK source. The output directory must be new and its parent must already exist.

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

The output contains `peerunlock-android-v<VERSION>.apk`, `SHA256SUMS` covering the APK and `build.json`, and `build.json` recording the two APK hashes, certificate hash, source commit, app versions and qualified mobile archive version and SHA-256. Independent build comparison remains a maintainer qualification step.

## Disposable signing test

Supply a qualified unsigned APK and its full source commit. With Python 3.11+, OpenSSL, Git, coreutils, unzip, the JDK and SDK available, run the following from the checkout. The test makes its own password and temporary 4096-bit key and removes all temporary assets.

```sh
python3 -B tools/test-sign-release.py /absolute/path/to/qualified-unsigned.apk FULL_SOURCE_COMMIT -v
```
