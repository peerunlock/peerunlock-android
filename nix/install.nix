{ writeShellApplication, coreutils, jdk, sdkRoot, apk }:

writeShellApplication {
  name = "install-peerunlock";
  runtimeInputs = [ coreutils jdk ];
  text = ''
    umask 077
    keyDir="''${XDG_DATA_HOME:-$HOME/.local/share}/peerunlock-android"
    mkdir -p "$keyDir"
    work=$(mktemp -d "$keyDir/peerunlock-install.XXXXXXXX")
    trap 'rm -rf "$work"' EXIT
    key="$keyDir/debug.keystore"
    if [[ ! -e "$key" ]]; then
      keytool -genkeypair -keystore "$work/debug.keystore" -storetype JKS \
        -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
        -dname 'CN=PeerUnlock Android Development' -storepass android -keypass android
      # Another concurrent installer may have created the key first.
      ln "$work/debug.keystore" "$key" || test -f "$key"
    fi
    export JAVA_HOME=${jdk.home}
    "${sdkRoot}/build-tools/35.0.0/apksigner" sign --ks "$key" --ks-key-alias androiddebugkey \
      --ks-pass pass:android --key-pass pass:android \
      --out "$work/peerunlock.apk" "${apk}/peerunlock-debug.apk"
    if result=$("${sdkRoot}/platform-tools/adb" install -r "$work/peerunlock.apk" 2>&1); then
      printf '%s\n' "$result"
    else
      printf '%s\n' "$result" >&2
      if [[ "$result" == *INSTALL_FAILED_UPDATE_INCOMPATIBLE* || "$result" == *"signatures do not match"* ]]; then
        echo "PeerUnlock update rejected. Retry with the keystore that signed the installed app." >&2
        echo "Installer keystore: $key. Keep the installed app and its enrolled identity." >&2
      fi
      exit 1
    fi
  '';
}
