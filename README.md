# PeerUnlock for Android

Unlock a pending LUKS request from an enrolled Android phone. PeerUnlock supports Android 9 (API 28) and later on arm64-v8a and x86_64.

## Install

If you already use PeerUnlock, carry over the key that signed your installed app before the first update. An in-place update preserves your identity and enrolled servers. [Development signing](CONTRIBUTING.md#development-signing)

Connect your Android device, enable USB debugging and run this from the checkout.

```sh
nix run .#install
```

## Enroll and unlock

1. Open **Identity**, choose **Create identity**, and copy the public ID to the daemon’s client allowlist. The private seed is encrypted with Android Keystore and stays on the device.
2. **Add server** accepts a friendly name and the daemon’s independently verified public ID. Leave the address blank for discovery and relays, or enter a numeric socket for direct-only operation. **Details** lets you inspect, rename, remove or explicitly replace a pin.
3. **Refresh all** checks the list. Each server also has its own **Refresh**. A connection failure leaves the server’s disk and boot state undetermined.
4. **Unlock** checks authenticated Status again. If the daemon is awaiting a passphrase, **Submit once** sends it for that exact request. If delivery is unconfirmed or the outcome is unknown, the disk may have unlocked. Check the server independently before another attempt. An observed disk unlock still requires independent verification of boot completion.

Application source is available under either the [MIT License](LICENSE-MIT) or the [Apache License 2.0](LICENSE-APACHE). Native component notices ship in the APK.
