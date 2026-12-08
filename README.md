# PeerUnlock for Android

Enroll this installation’s public ID on a PeerUnlock daemon, pin the daemon’s independently verified ID, and use an authenticated status check to unlock a pending disk request. The app supports Android 9 (API 28) and later on arm64-v8a and x86_64. Dark and light themes follow the system.

## Build and install

With sibling application and main-repository checkouts, prepare the accepted native archive on the maintainer’s build host. The Android build consumes one local archive for both ABIs, the generated Kotlin, and the license notices.

```sh
(cd ../peerunlock && nix build -L ./mobile)
mkdir -p vendor
cp ../peerunlock/result/peerunlock-mobile-android.tar.gz vendor/
direnv allow
./gradlew assembleDebug
adb install -r build/outputs/apk/debug/peerunlock-android-debug.apk
```

Run these commands from the Android checkout. `nix develop` also opens the pinned shell. Using the shell requires acceptance of the Android SDK license. Gradle fetches its pinned distribution and Android dependencies on first use. The shell supplies JDK 17, Android SDK Platform 35, Build Tools 35.0.0, platform-tools 37.0.3 and command-line tools 16.0. The project uses Gradle 8.11.1, AGP 8.10.1 and Kotlin/Compose compiler 2.2.10. The lock reuses the main repository’s Nixpkgs revision.

| Native input | Reviewed value |
| --- | --- |
| PeerUnlock source revision | `ede99de31d52bc6c44cea8c7844091cd765de0c5` |
| Archive | `peerunlock-mobile-android.tar.gz` |
| SHA-256 | `9222275ce1c8de168da17dad127c1b1118709699a7303c5975a570dd2487190e` |
| Runtime dependencies | JNA 5.17.0 Android AAR and kotlinx-coroutines 1.10.2 |

The SHA-256 identifies the locally assembled archive recorded in Review 40. The build checks it before unpacking. If a separate Nix realization produces different bytes, compare its provenance, bindings, libraries and notices before deliberately updating the hash in the build and this receipt. Use a daemon from the matching source revision. [Native interface and qualification](https://github.com/peerunlock/peerunlock/blob/ede99de31d52bc6c44cea8c7844091cd765de0c5/review/40-mobile-client-library.md)

## Enroll and unlock

1. Open **Identity**, choose **Create identity**, and copy the public ID to the daemon’s client allowlist. Each installation has its own identity. Verify enrollment through an independent channel.
2. Choose **Add server**. Enter a name and the independently verified 64-character lowercase hexadecimal daemon ID. Leave the address empty for normal discovery and relays, or supply a numeric socket such as `192.0.2.8:61212` or `[2001:db8::8]:61212` for direct-only connectivity. **Edit** lets you rename, remove or explicitly replace a pin.
3. The list checks authenticated Status on foreground entry and network changes. **Refresh** updates it on demand. A failed connection leaves power, disk and boot state undetermined.
4. **Unlock** performs a fresh Status check. Only an awaiting request opens passphrase entry. **Submit once** uses the same pin and request ID. **Stop waiting** requests native cancellation. If delivery is unconfirmed or the daemon reports an unknown result, the server may have unlocked. Check it independently. Each subsequent attempt requires a new check and fresh operator input.
5. An observed unlock confirms an open target mapping. Verify normal boot independently.

## Identity, lifecycle and secret handling

Android Keystore holds a non-exportable AES-256 key. The app encrypts the library-generated 32-byte seed with AES-GCM, a provider-generated 96-bit nonce and a 128-bit tag. The envelope and server database live in the private no-backup directory. An incomplete pair, inaccessible key or failed authentication blocks identity use. Creation requires an explicit action and refuses an existing key or envelope. After loss or deliberate reinstall, revoke the previous public ID and enroll the new one. Removing a saved server only removes its local pin.

Foreground checks reuse a native endpoint per transport mode. Each endpoint receives DNS addresses from the active network’s link properties. Leaving the foreground, recreating the Activity or changing networks invalidates pending input, cancels outstanding work and shuts down old endpoints. A submission already in progress can still return its typed result. If Android restores an Activity with an outstanding submission marker, it presents a delivery warning. The marker contains only the server name, with the public outcome added when available.

Passphrase entry uses a masked, unsaved editable buffer and a secure window. The app disables clipboard actions, autofill and input undo for that field, and asks the keyboard to skip personalized learning. It UTF-8 encodes directly into mutable buffers, clears the field, and wipes owned seed and passphrase buffers. The native binding copies submission bytes before its first suspension. The app does not log, cache, save or analyze passphrases. Clearing an editable field cannot guarantee erasure of its backing storage. Android, the keyboard, garbage collection, Keystore providers, JNA, UniFFI serialization and transport internals may retain temporary copies. The native endpoint holds the signing identity until shutdown.

[Development and device qualification](CONTRIBUTING.md)
