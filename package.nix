{ lib, stdenvNoCC, unzip, gradle, tools, env, release ? false }:

let
  version = lib.removeSuffix "\n" (builtins.readFile ./VERSION);
  variant = if release then "release" else "debug";
  taskSuffix = if release then "Release" else "Debug";
  apkName = if release then "peerunlock-${version}-unsigned.apk" else "peerunlock-debug.apk";
in
stdenvNoCC.mkDerivation (final: env // {
  pname = if release then "peerunlock-android-unsigned-release" else "peerunlock-android";
  inherit version;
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
  gradleBuildTask = "assemble${taskSuffix}";
  gradleCheckTask = "test${taskSuffix}UnitTest lint${taskSuffix}";
  gradleUpdateTask = "assembleDebug testDebugUnitTest lintDebug assembleRelease testReleaseUnitTest lintRelease";
  doCheck = release;
  allowSubstitutes = !release;
  postCheck = ''
    bash tools/verify-apk.sh ${variant}
  '';
  installPhase = ''
    runHook preInstall
    install -Dm644 build/outputs/apk/${variant}/peerunlock-android-${variant}-unsigned.apk "$out/${apkName}"
    runHook postInstall
  '';
})
