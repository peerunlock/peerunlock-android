# Shared runtime body for the development installer and test-device Nix apps.
set -euo pipefail
umask 077
sdk=$1
app=$2
mode=$3
shift 3
classArgs=()
case "$mode" in
  install) [[ $# == 0 ]] || { echo "Usage: nix run .#install" >&2; exit 2; } ;;
  test-device)
    testApk=$1
    shift
    if (( $# > 1 )) || { (( $# == 1 )) && [[ ! $1 =~ ^([a-zA-Z_][a-zA-Z0-9_]*\.)+[a-zA-Z_][a-zA-Z0-9_]*$ ]]; }; then
      echo "Usage: nix run .#test-device -- [fully.qualified.TestClass]" >&2
      exit 2
    fi
    if (( $# == 1 )); then classArgs=(-e class "$1"); fi
    ;;
  *) exit 2 ;;
esac

# adb honors ANDROID_SERIAL and rejects ambiguous selection. Pin its answer across calls.
adb="$sdk/platform-tools/adb"
if ! serial=$("$adb" get-serialno) || [[ -z $serial || $serial == unknown ]]; then
  echo "Select an available device with ANDROID_SERIAL and retry." >&2
  exit 1
fi
device=("$adb" -s "$serial")

keyDir="${XDG_DATA_HOME:-$HOME/.local/share}/peerunlock-android"
mkdir -p "$keyDir"
work=$(mktemp -d "$keyDir/peerunlock-install.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM
key="$keyDir/debug.keystore"
if [[ ! -e "$key" ]]; then
  keytool -genkeypair -keystore "$work/debug.keystore" -storetype JKS \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname 'CN=PeerUnlock Android Development' -storepass android -keypass android
  # Another concurrent installer may have created the key first.
  ln "$work/debug.keystore" "$key" || test -f "$key"
fi

sign() {
  "$sdk/build-tools/35.0.0/apksigner" sign --ks "$key" --ks-key-alias androiddebugkey \
    --ks-pass pass:android --key-pass pass:android --out "$2" "$1"
}

install_apk() {
  local result
  if result=$("${device[@]}" install -r "$@" 2>&1); then
    printf '%s\n' "$result"
  else
    printf '%s\n' "$result" >&2
    if [[ "$result" == *INSTALL_FAILED_UPDATE_INCOMPATIBLE* || "$result" == *"signatures do not match"* ]]; then
      echo "PeerUnlock update rejected. Retry with the keystore that signed the installed package." >&2
      echo "Installer keystore: $key. Keep the installed app and its enrolled identity." >&2
    fi
    exit 1
  fi
}

sign "$app" "$work/peerunlock.apk"
if [[ $mode == test-device ]]; then sign "$testApk" "$work/instrumentation.apk"; fi
install_apk "$work/peerunlock.apk"
if [[ $mode == install ]]; then exit 0; fi
install_apk -t "$work/instrumentation.apk"

# am can exit zero for failed tests. Require a completed, nonempty JUnit run.
"${device[@]}" shell am instrument -w -r "${classArgs[@]}" \
  org.peerunlock.android.test/androidx.test.runner.AndroidJUnitRunner | tee "$work/results"
if ! awk '
  { sub(/\r$/, "") }
  /^INSTRUMENTATION_STATUS_CODE: 0$/ { passed++ }
  /^INSTRUMENTATION_STATUS_CODE: -[12]$/ || /^INSTRUMENTATION_(FAILED|ABORTED):/ ||
      /^INSTRUMENTATION_RESULT: shortMsg=/ { failed = 1 }
  /^INSTRUMENTATION_RESULT: stream=/ { summary = 1 }
  summary && /^OK \([1-9][0-9]* tests?\)$/ { ok = 1 }
  NF { last = $0 }
  END { exit !(passed && ok && !failed && last == "INSTRUMENTATION_CODE: -1") }
' "$work/results"; then
  echo "Instrumentation failed or did not report a completed passing run." >&2
  exit 1
fi
