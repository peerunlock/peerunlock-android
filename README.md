<img src="src/main/res/mipmap-xhdpi/ic_launcher.png" width="72" height="72" alt="">

# PeerUnlock for Android

Android client for PeerUnlock — peer-to-peer remote disk unlocking at boot.

When a server restarts and waits for its LUKS disk passphrase, you can check its status and unlock it from an enrolled phone, before remote login is available. [Main PeerUnlock project](https://github.com/peerunlock/peerunlock)

## Install

Requires Android 9 (API 28) or later on arm64-v8a or x86_64. From the official Android GitHub Releases page, choose a published version, download its signed APK (`peerunlock-android-v<VERSION>.apk`), verify it and open it on your device to install. [Android releases](https://github.com/peerunlock/peerunlock-android/releases) · [Verify the release signature and reproduce the build](release/README.md#public-verification)

## Enroll and unlock

1. Open **Identity**, tap **Create identity**, then **Copy public ID**. On the server, add that public ID to the PeerUnlock daemon’s client allowlist and deploy the updated boot configuration. The private identity stays on the phone. [Server setup](https://github.com/peerunlock/peerunlock/blob/main/docs/guides/NIXOS.md)
2. Tap **Add server**. Enter a name and the server’s public ID after verifying it at the server console. Leave the direct address blank for discovery and relay support, or enter a numeric IP address and port under **Advanced settings** for a direct-only connection.
3. Pull down to refresh the server list. Tap a server marked **Awaiting unlock**. The app checks the pinned server’s status again before asking for the disk passphrase. Enter it and tap **Unlock** to submit once for that request.

The server row shows the outcome. If delivery or the result is uncertain, check the server independently before trying again. A disk unlock confirms that the volume opened. Verify separately that the server finished booting.

For development, see [CONTRIBUTING.md](CONTRIBUTING.md).

Application source is available under either the [MIT License](LICENSE-MIT) or the [Apache License 2.0](LICENSE-APACHE). Native component notices ship in the APK.
