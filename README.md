<img src="src/main/res/mipmap-xhdpi/ic_launcher.png" width="72" height="72" alt="">

# PeerUnlock for Android

Android client for PeerUnlock — peer-to-peer remote disk unlocking at boot.

**No SSH, VPNs, port forwarding, or dedicated key servers.**

When a server restarts and waits for its LUKS disk passphrase, you can check its status and unlock it from an enrolled phone before remote login is available. [Main PeerUnlock project](https://github.com/peerunlock/peerunlock)

## Download and install

**[Download the latest official GitHub release](https://github.com/peerunlock/peerunlock-android/releases/latest)**

Requires **Android 11 (API 30) or later** on **arm64-v8a** or **x86_64**, even for manual passphrase entry.

[PeerUnlock for Android v0.2.2](https://github.com/peerunlock/peerunlock-android/releases/tag/v0.2.2) bundles **native PeerUnlock v0.1.3**. Match the native version to the daemon in the server’s booted entry. [Matching releases and supported platforms](https://github.com/peerunlock/peerunlock/blob/main/docs/guides/README.md#matching-releases)

Under **Assets**, download the signed `peerunlock-android-v0.2.2.apk`. Skip the `-unsigned.apk` file. [Verify the signing identity](#verify-the-signing-identity), then open the signed APK on your phone and tap **Install**.

[Check status](#check-server-status) · [Unlock](#unlock-with-a-passphrase) · [Biometric unlocking](#biometric-unlocking) · [Update in place](#update-the-app) · [Recovery](#troubleshooting-and-recovery)

## Enroll and unlock

1. **Create a client identity.** Open **Identity**, tap **Create identity**, then **Copy public ID**. The private identity stays on the phone.
2. **Authorize the phone.** Have the server administrator verify the phone’s public ID through a trusted channel and [add it to the server’s client allowlist](https://github.com/peerunlock/peerunlock/blob/main/docs/guides/MANAGING-IDENTITIES.md#authorize-another-client). For a new deployment, follow [server setup](https://github.com/peerunlock/peerunlock/blob/main/docs/guides/NIXOS.md).
3. **Enroll the server.** Verify the server’s full public ID at its console. Tap **Add server** and enter a name and the verified **Server public ID**. Leave the direct address blank for discovery and relays, or enter a numeric IP address and port under **Advanced settings** for a direct-only connection. Tap **Save** to pin the ID.

Before relying on the phone, [test a local console unlock with networking disconnected](https://github.com/peerunlock/peerunlock/blob/main/docs/guides/QUICKSTART.md#test-recovery-then-try-a-remote-boot). Keep the disk passphrase available independently of the phone.

### Check server status

PeerUnlock checks servers on launch, when you return to the app and periodically while it’s active. **Pull down** to refresh all servers. **Tap a row without an arrow** to check just that server. The ring beside its name starts empty, fills as the check uses its allotted time and disappears when the check ends.

| Status | What to do |
| --- | --- |
| **Awaiting unlock** | The server is asking for a passphrase. Tap the row with the arrow to unlock. |
| **No pending unlock** | The server answered without a pending request. Check the console if you expected one. |
| **Unreachable** | The connection failed or timed out. Try normal login first. The server may have finished booting. |
| **Unknown** | No current result yet. Wait for a check or refresh. |
| **Unlock unavailable** | The server answered but cannot handle an unlock. Check the local disk prompt. |
| **Status unavailable** | Open **Details → Diagnostics** for the reason. |

The age beside a status shows how long the app has observed that state. Returning to the app or changing networks clears live status until a new check finishes. Long-press the row and open **Details → Diagnostics** for the last completed check time.

### Unlock with a passphrase

1. Only unlock a boot you expect. Tap the **Awaiting unlock** row with the arrow. PeerUnlock checks the pinned server again for a fresh request before prompting.
2. Check the server name, enter the disk passphrase and tap **Unlock** to submit once for that request. PeerUnlock never retries automatically.

**Cancel** stops the attempt before submission. Once the dialog says **Waiting for the unlock result…**, **Stop waiting** ends the wait for a reply. It cannot recall the passphrase. The server may still unlock.

**Last unlock** shows the latest outcome and its age, saved separately from live status across app restarts. **Successful** means the server observed the disk open. A green check can appear for up to a minute, even if the server becomes **Unreachable**. Verify boot completion separately.

If the outcome is **Unconfirmed** or you’re unsure about delivery, the disk may already be open. **Before another attempt, check the server independently** at the console or through normal login.

### Biometric unlocking

Saving a passphrase requires eligible hardware, a secure screen lock and an enrolled strong biometric. Authenticate each time you save or use it.

- **Save while unlocking.** Choose **Unlock and save** instead of **Unlock**.
- **Save without unlocking.** Long-press the server, open **Details → Biometric unlocking** and tap **Enable**. Enter the passphrase and tap **Save passphrase**.
- **Use a saved passphrase.** Tap the **Awaiting unlock** row with the arrow. After the fresh check, confirm the server and authenticate for one unlock, or choose **Enter passphrase** for manual entry.
- **Remove or replace.** In **Details → Biometric unlocking**, tap **Disable** to remove the saved passphrase or **Replace** to enter a new one. Tapping **Replace saved passphrase** discards the previous one even if replacement fails.

A saved passphrase starts **Unverified**. **Verified** means the app observed a disk unlock after submitting that saved passphrase. Entering a passphrase manually and tapping **Unlock** leaves the saved credential’s verification unchanged.

If the server reports another request after submission of the saved passphrase (**Still locked**), the app removes that passphrase and offers manual entry after a fresh check.

Saved passphrases cannot be revealed or exported. If a biometric enrollment or lock-screen change invalidates the key, enter the passphrase manually.

## Update the app

Check that `mobile_library_version` in the new release’s `build.json` [matches the server daemon](https://github.com/peerunlock/peerunlock/blob/main/docs/guides/README.md#matching-releases). [Verify the signed APK](#verify-the-signing-identity) and install it over the existing app. Confirm your public ID under **Identity** and check the server list afterward.

**Uninstalling PeerUnlock or clearing app data removes the phone’s client identity, server enrollments and saved passphrases.**

For optional updates, add the [official repository](https://github.com/peerunlock/peerunlock-android) to [Obtainium](https://github.com/ImranR98/Obtainium) and select the signed APK.

## Troubleshooting and recovery

- **Lost phone or compromised client identity.** [Revoke the phone’s public ID on every affected server](https://github.com/peerunlock/peerunlock/blob/main/docs/guides/MANAGING-IDENTITIES.md#lost-or-compromised-client). The app’s **Remove** action only affects the phone. Change any disk passphrase that may have been exposed. On a trusted phone, [create and authorize a new identity and enroll the servers again](#enroll-and-unlock).
- **Unexpected server ID.** Stop remote unlocks and [verify the change at a trusted console](https://github.com/peerunlock/peerunlock/blob/main/docs/guides/MANAGING-IDENTITIES.md#lost-or-compromised-server-identity). Replacing the pinned ID removes the saved passphrase.
- **Network session cleanup failed.** Check any uncertain unlock independently first. If checks or unlocking stall, open Android **Settings → Apps → PeerUnlock → Force stop**, then reopen the app. Keep the app data intact.

Use the server’s normal console prompt if remote unlocking fails. [Server troubleshooting and local recovery](https://github.com/peerunlock/peerunlock/blob/main/docs/guides/TROUBLESHOOTING.md)

## Verify the signing identity

The package ID is **`org.peerunlock.android`**. Compare the signing certificate’s **SHA-256 fingerprint** with this value from a trusted copy of the README.

```text
5e81fd26db44844d88a7b86e03d685c6cfddc8b9817edc2c5d152eea2db4da7e
```

**On Android**, open the downloaded APK in [AppVerifier](https://github.com/soupslurpr/AppVerifier) and compare its package ID and signing certificate fingerprint with the values above. Ignore case and colon separators when comparing the fingerprint.

**On a computer**, use Android SDK Build Tools. Substitute the signed APK’s filename for other releases.

```sh
apksigner verify --verbose --print-certs peerunlock-android-v0.2.2.apk
aapt dump badging peerunlock-android-v0.2.2.apk
```

Check that `aapt` reports the package ID above. Confirm that `apksigner` reports `Verifies`, exactly one signer and a matching `Signer #1 certificate SHA-256 digest`. Stop if any check fails. [Enrolled public certificate](release/certificate.der) · [Canonical SHA-256 fingerprint](release/certificate.sha256)

Each release’s `SHA256SUMS` lists checksums for that release’s files. [Detailed public verification and reproducible build instructions](release/README.md#public-verification)

## Security

- **Authenticated connections.** PeerUnlock verifies the server's enrolled identity before requesting your disk passphrase.
- **Hybrid post-quantum key establishment.** End-to-end connections require both classical and post-quantum key establishment.
- **Protected client identity.** Your private identity is encrypted at rest using an Android Keystore-backed key.
- **Optional passphrase storage.** A saved disk passphrase is encrypted with a hardware-backed Android Keystore key bound to this server and installation. Any eligible strong biometric already enrolled on the phone can authorize use. The ciphertext length can disclose approximate passphrase length. A compromised app process, malicious signed update, hostile keyboard or compromised operating system can capture plaintext during entry or use.
- **Explicit unlocking.** The application never automatically submits a passphrase. Sensitive input is protected against screenshots.

See the [main PeerUnlock project](https://github.com/peerunlock/peerunlock) for architecture and security details.

For development, see [CONTRIBUTING.md](CONTRIBUTING.md).

Application source is available under either the [MIT License](LICENSE-MIT) or the [Apache License 2.0](LICENSE-APACHE). Native component notices ship in the APK.
