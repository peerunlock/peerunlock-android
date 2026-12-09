{ lib, stdenvNoCC, unzip, gradle, tools, env }:

stdenvNoCC.mkDerivation (final: env // {
  pname = "peerunlock-android";
  version = "0.1-dev";
  meta.license = with lib.licenses; [ mit asl20 ];
  src = ./.;
  nativeBuildInputs = tools ++ [ unzip ];
  mitmCache = gradle.fetchDeps {
    pkg = final.finalPackage;
    data = ./package-deps.json;
  };
  __darwinAllowLocalNetworking = true;
  preConfigure = ''
    export ANDROID_USER_HOME="$TMPDIR/android-user"
    mkdir -p "$ANDROID_USER_HOME"
    gradleFlagsArray+=("-Duser.home=$TMPDIR")
  '';
  gradleFlags = [ "-Pandroid.builder.sdkDownload=false" ];
  gradleBuildTask = "assembleDebug";
  gradleCheckTask = "testDebugUnitTest lintDebug";
  gradleUpdateTask = "${final.gradleBuildTask} ${final.gradleCheckTask}";
  postCheck = ''
    apk=build/outputs/apk/debug/peerunlock-android-debug-unsigned.apk
    for abi in arm64-v8a x86_64; do
      unzip -p "$apk" "lib/$abi/libpeerunlock_mobile.so" | cmp - "build/peerunlock-mobile/jniLibs/$abi/libpeerunlock_mobile.so"
      unzip -tq "$apk" "lib/$abi/libjnidispatch.so"
    done
    for notice in LICENSES.txt licenses/NOTICE licenses/NOTICE.toolchain; do
      unzip -p "$apk" "assets/peerunlock-mobile/$notice" | cmp - "build/peerunlock-mobile/assets/peerunlock-mobile/$notice"
    done
  '';
  installPhase = ''
    runHook preInstall
    install -Dm644 build/outputs/apk/debug/peerunlock-android-debug-unsigned.apk "$out/peerunlock-debug.apk"
    runHook postInstall
  '';
})
