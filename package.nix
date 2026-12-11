{ lib, stdenvNoCC, unzip, gradle, tools, env, release ? false, instrumentation ? false }:

let
  version = lib.removeSuffix "\n" (builtins.readFile ./VERSION);
  variant = if release then "release" else "debug";
  taskSuffix = if release then "Release" else "Debug";
  apkName = if release then "peerunlock-${version}-unsigned.apk" else "peerunlock-debug.apk";
  apkSource = { withChecks, withAndroidTest }: lib.fileset.toSource {
    root = ./.;
    fileset = lib.fileset.unions ([
      ./src/main
      ./build.gradle.kts
      ./settings.gradle.kts
      ./gradle.properties
      ./VERSION
      ./VERSION_CODE
      ./LICENSE-APACHE
      ./LICENSE-MIT
    ] ++ lib.optionals withChecks [
      ./src/test
      ./lint.xml
      ./tools/verify-apk.sh
    ] ++ lib.optional withAndroidTest ./src/androidTest);
  };
in
stdenvNoCC.mkDerivation (final: env // {
  pname = if release then "peerunlock-android-unsigned-release"
    else if instrumentation then "peerunlock-android-device-tests" else "peerunlock-android";
  inherit version;
  meta.license = with lib.licenses; [ mit asl20 ];
  src = apkSource {
    withChecks = final.doCheck;
    # Debug lint also analyzes the Android test source set.
    withAndroidTest = instrumentation || (final.doCheck && !release);
  };
  nativeBuildInputs = tools ++ [ unzip ];
  mitmCache = gradle.fetchDeps {
    # The updater invoked from the default debug package runs both variants' tests and lint.
    pkg = final.finalPackage.overrideAttrs {
      src = apkSource { withChecks = true; withAndroidTest = true; };
    };
    data = ./package-deps.json;
  };
  __darwinAllowLocalNetworking = true;
  preConfigure = ''
    export ANDROID_USER_HOME="$TMPDIR/android-user"
    mkdir -p "$ANDROID_USER_HOME"
    gradleFlagsArray+=("-Duser.home=$TMPDIR")
  '';
  gradleFlags = [ "-Pandroid.builder.sdkDownload=false" ];
  gradleBuildTask = "assemble${taskSuffix}" + lib.optionalString instrumentation " assembleDebugAndroidTest";
  gradleCheckTask = "test${taskSuffix}UnitTest lint${taskSuffix}";
  gradleUpdateTask = "assembleDebug assembleDebugAndroidTest testDebugUnitTest lintDebug assembleRelease testReleaseUnitTest lintRelease";
  doCheck = release;
  allowSubstitutes = !release;
  postCheck = ''
    bash tools/verify-apk.sh ${variant}
  '';
  installPhase = ''
    runHook preInstall
    install -Dm644 build/outputs/apk/${variant}/peerunlock-android-${variant}-unsigned.apk "$out/${apkName}"
    ${lib.optionalString instrumentation ''
      install -Dm644 build/outputs/apk/androidTest/debug/peerunlock-android-debug-androidTest.apk "$out/instrumentation.apk"
    ''}
    runHook postInstall
  '';
})
