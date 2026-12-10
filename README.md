# PeerUnlock for Android

Unlock a pending LUKS request from an enrolled Android phone. PeerUnlock supports Android 9 (API 28) and later on arm64-v8a and x86_64.

## Install

Published releases include signed and unsigned APKs, checksums and build metadata. [Verify a release](release/README.md#public-verification)

If you already use PeerUnlock, carry over the key that signed your installed app before the first update. An in-place update preserves your identity and enrolled servers. [Development signing](CONTRIBUTING.md#development-signing)

Connect your Android device, enable USB debugging and run this from the checkout.

```sh
nix run .#install
```

## Enroll and unlock

1. Open **Identity**, choose **Create identity**, and copy the public ID to the daemon’s client allowlist. The private seed is encrypted with Android Keystore and stays on the device.
2. Tap **Add server** and enter a server name and the daemon’s independently verified public ID. Under **Advanced settings**, leave the direct address blank for discovery and relays, or enter a numeric socket for direct-only operation. Swipe a row toward the start of the line or long-press it to reveal **Details** and **Remove**. Replacing a pin and removing a server both require confirmation.
3. Status refreshes on opening or returning to the list and every 30 seconds while it is active. Pull down to check immediately. Active unlocks and servers awaiting unlock appear first, followed by recent results. A connection failure leaves disk and boot state undetermined.
4. Tap a server showing **Awaiting unlock**. After a fresh authenticated status check, enter its passphrase and tap **Unlock** to submit once for that exact request. The dialog closes and the server row shows progress and the outcome. A chevron marks rows that can start a fresh unlock check. Other rows check status when tapped. Details shows the last outcome and current status separately, with available times from this session. If delivery is unconfirmed or the outcome is unknown, check the server independently before another attempt. An observed disk unlock still requires independent verification of boot completion.

The entry dialog is protected against screenshots and recent-app previews. After submission the app clears the field and closes the protected dialog. The app disables input saving, autofill, clipboard actions and personalized keyboard learning for the field. It clears the editable text and its own temporary byte buffers. Android, the keyboard, and the managed runtime can hold internal copies whose erasure the app cannot guarantee.

Application source is available under either the [MIT License](LICENSE-MIT) or the [Apache License 2.0](LICENSE-APACHE). Native component notices ship in the APK.
