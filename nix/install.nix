{ writeShellApplication, coreutils, jdk, sdkRoot, apk }:

writeShellApplication {
  name = "install-peerunlock";
  runtimeInputs = [ coreutils jdk ];
  text = ''
    umask 077
    keyDir="''${ANDROID_USER_HOME:-$HOME/.android}"
    mkdir -p "$keyDir"
    work=$(mktemp -d "$keyDir/peerunlock-install.XXXXXXXX")
    trap 'rm -rf "$work"' EXIT
    key="$keyDir/debug.keystore"
    if [[ ! -e "$key" ]]; then
      keytool -genkeypair -keystore "$work/debug.keystore" -storetype JKS \
        -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
        -dname 'CN=Android Debug,O=Android,C=US' -storepass android -keypass android
      # Another concurrent installer may have created the key first.
      ln "$work/debug.keystore" "$key" || test -f "$key"
    fi
    export JAVA_HOME=${jdk.home}
    "${sdkRoot}/build-tools/35.0.0/apksigner" sign --ks "$key" --ks-key-alias androiddebugkey \
      --ks-pass pass:android --key-pass pass:android \
      --out "$work/peerunlock.apk" "${apk}/peerunlock-debug.apk"
    "${sdkRoot}/platform-tools/adb" install -r "$work/peerunlock.apk"
  '';
}
