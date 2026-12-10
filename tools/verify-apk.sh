#!/usr/bin/env bash
# No extra arguments: also compare against the Gradle assembly inputs.
set -euo pipefail
export LC_ALL=C
(( $# == 1 || $# == 4 )) || { echo "Expected VARIANT [APK VERSION VERSION_CODE]" >&2; exit 2; }
variant=${1:?expected debug or release}
case "$variant" in debug|release) ;; *) exit 2 ;; esac
apk=${2:-build/outputs/apk/$variant/peerunlock-android-$variant-unsigned.apk}
version=${3:-$(cat VERSION)}
code=${4:-$(cat VERSION_CODE)}
tools="$ANDROID_HOME/build-tools/35.0.0"
badging=$("$tools/aapt" dump badging "$apk")
expected="package: name='org.peerunlock.android' versionCode='$code' versionName='$version'"
[[ "$badging" == "$expected "* ]] || { echo "Unexpected APK metadata: ${badging%%$'\n'*}" >&2; exit 1; }
if grep -qx application-debuggable <<< "$badging"; then
  [[ "$variant" == debug ]]
else
  [[ "$variant" == release ]]
fi

unzip -tq "$apk"
entries=$(unzip -Z1 "$apk")
abis=$(awk -F/ '$1 == "lib" {print $2}' <<< "$entries" | sort -u)
[[ "$abis" == $'arm64-v8a\nx86_64' ]]
for abi in arm64-v8a x86_64; do
  grep -Fxq "lib/$abi/libpeerunlock_mobile.so" <<< "$entries"
  if (( $# == 1 )); then
    unzip -p "$apk" "lib/$abi/libpeerunlock_mobile.so" | cmp - "build/peerunlock-mobile/jniLibs/$abi/libpeerunlock_mobile.so"
  fi
  for library in libjnidispatch.so libandroidx.graphics.path.so; do
    grep -Fxq "lib/$abi/$library" <<< "$entries"
  done
done
assets=build/peerunlock-mobile/assets/peerunlock-mobile
for notice in LICENSES.txt licenses/NOTICE licenses/NOTICE.toolchain; do
  grep -Fxq "assets/peerunlock-mobile/$notice" <<< "$entries"
  if (( $# == 1 )); then
    unzip -p "$apk" "assets/peerunlock-mobile/$notice" | cmp - "$assets/$notice"
  fi
done

if signature=$("$tools/apksigner" verify "$apk" 2>&1); then
  echo "APK already signed" >&2
  exit 1
fi
[[ "$signature" == $'DOES NOT VERIFY\nERROR: Missing META-INF/MANIFEST.MF' ]] || { echo "$signature" >&2; exit 1; }
