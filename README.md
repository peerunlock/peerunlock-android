<img src="src/main/res/mipmap-xhdpi/ic_launcher.png" width="72" height="72" alt="">

# PeerUnlock for Android

Android client for PeerUnlock — peer-to-peer remote disk unlocking at boot.

**No SSH, VPNs, port forwarding, or dedicated key servers.**

When a server restarts and waits for its LUKS disk passphrase, you can check its status and unlock it from an enrolled phone before remote login is available. [Main PeerUnlock project](https://github.com/peerunlock/peerunlock)

## Download and install

**[Download the latest official GitHub release](https://github.com/peerunlock/peerunlock-android/releases/latest)**

Requires **Android 9 (API 28) or later** on **arm64-v8a** or **x86_64**.

- `peerunlock-android-v<VERSION>.apk` is the signed APK. Verify it before opening it on your device to install.
- `peerunlock-android-v<VERSION>-unsigned.apk` is for comparing reproducible builds.

### Verify the signing identity

The package ID is **`org.peerunlock.android`**. The production signing certificate has this **SHA-256 fingerprint**:

```text
5e81fd26db44844d88a7b86e03d685c6cfddc8b9817edc2c5d152eea2db4da7e
```

**On Android**, open the downloaded APK in AppVerifier and compare its package ID and signing certificate fingerprint with the values above. Ignore case and colon separators when comparing the fingerprint. [AppVerifier](https://github.com/soupslurpr/AppVerifier)

**On a computer**, run `apksigner` from Android SDK Build Tools. Replace `peerunlock-android-v<VERSION>.apk` with the filename of the signed APK you downloaded.

```sh
apksigner verify --verbose --print-certs 'peerunlock-android-v<VERSION>.apk'
```

Confirm verification succeeds and the sole signer’s `Signer #1 certificate SHA-256 digest` matches the fingerprint above. The fingerprint identifies the production signer across releases. [Enrolled public certificate](release/certificate.der) · [Canonical SHA-256 fingerprint](release/certificate.sha256)

Each release’s `SHA256SUMS` lists checksums for that release’s files. [Detailed public verification and reproducible build instructions](release/README.md#public-verification)

For optional updates, add the official PeerUnlock Android repository to Obtainium and select the signed APK. Use the signing identity above to verify downloads from that source. [Obtainium](https://github.com/ImranR98/Obtainium) · [Official repository](https://github.com/peerunlock/peerunlock-android)

## Enroll and unlock

1. Open **Identity**, tap **Create identity**, then **Copy public ID**. On the server, add that public ID to the PeerUnlock daemon’s client allowlist and deploy the updated boot configuration. The private identity stays on the phone. [Server setup](https://github.com/peerunlock/peerunlock/blob/main/docs/guides/NIXOS.md)
2. Tap **Add server**. Enter a name and the server’s public ID after verifying it at the server console. Leave the direct address blank for discovery and relay support, or enter a numeric IP address and port under **Advanced settings** for a direct-only connection.
3. Tap a server marked **Awaiting unlock**. The app checks server status on launch, when you return to the app and periodically while it’s active. You can also pull down to refresh. Before asking for the disk passphrase, the app checks the pinned server’s status again. Enter the passphrase and tap **Unlock** to submit once for that request.

If the first check takes longer than five seconds, the row shows **Unreachable** while the check continues. A later response updates the row. Open **Details** to see whether the check is still pending or why it failed.

The server row shows the unlock outcome. If delivery or the result is uncertain, check the server independently before trying again. A disk unlock confirms that the volume opened. Verify separately that the server finished booting.

**Uninstalling PeerUnlock or clearing its app data removes the phone’s client identity and saved servers.** If you lose the identity, remove its public ID from each server’s allowlist. Create a new identity, enroll it on each server and add the servers to the app again.

## Security

- **Authenticated connections.** PeerUnlock verifies the server's enrolled identity before requesting your disk passphrase.
- **Hybrid post-quantum key establishment.** End-to-end connections require both classical and post-quantum key establishment.
- **Protected client identity.** Your private identity is encrypted at rest using an Android Keystore-backed key.
- **No stored passphrases.** Disk passphrases are entered when needed and are not saved by the application.
- **Explicit unlocking.** The application never automatically submits a passphrase. Sensitive input is protected against screenshots.

See the [main PeerUnlock project](https://github.com/peerunlock/peerunlock) for architecture and security details.

For development, see [CONTRIBUTING.md](CONTRIBUTING.md).

Application source is available under either the [MIT License](LICENSE-MIT) or the [Apache License 2.0](LICENSE-APACHE). Native component notices ship in the APK.
