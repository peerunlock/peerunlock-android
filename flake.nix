{
  description = "PeerUnlock Android application";
  inputs.nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";

  outputs = { nixpkgs, ... }:
    let
      systems = [ "x86_64-linux" "aarch64-darwin" ];
      forSystem = system:
        let
          pkgs = import nixpkgs {
            inherit system;
            config = { allowUnfree = true; android_sdk.accept_license = true; };
          };
          jdk = pkgs.jdk17;
          gradle = pkgs.gradle_8.override { java = jdk; };
          sdk = (pkgs.androidenv.composeAndroidPackages {
            platformVersions = [ "35" ];
            buildToolsVersions = [ "35.0.0" ];
            cmdLineToolsVersion = "16.0";
            platformToolsVersion = "37.0.3";
            toolsVersion = null;
          }).androidsdk;
          sdkRoot = "${sdk}/libexec/android-sdk";
          tools = [ jdk gradle sdk ];
          env = {
            ANDROID_HOME = sdkRoot;
            JAVA_HOME = jdk.home;
            GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${sdkRoot}/build-tools/35.0.0/aapt2";
          };
          apk = pkgs.callPackage ./package.nix { inherit gradle tools env; };
          unsignedRelease = apk.override { release = true; };
          shell = pkgs.mkShell (env // { packages = tools; });
          install = pkgs.callPackage ./nix/install.nix { inherit apk sdkRoot jdk; };
          testDevice = install.override {
            apk = apk.override { instrumentation = true; };
            testDevice = true;
          };
          signRelease = pkgs.writeShellApplication {
            name = "sign-peerunlock-release";
            runtimeInputs = with pkgs; [ bash coreutils git gnugrep gawk diffutils unzip openssl jdk ];
            text = ''
              export ANDROID_HOME=${sdkRoot}
              export JAVA_HOME=${jdk.home}
              exec ${pkgs.python3}/bin/python3 -I ${./tools/sign-release.py} \
                ${./tools/verify-apk.sh} ${./release} "$@"
            '';
          };
          releaseCommand = command: pkgs.writeShellApplication {
            name = command;
            runtimeInputs = with pkgs; [
              bash coreutils git gh nix gnugrep gawk diffutils unzip openssl jdk
            ] ++ pkgs.lib.optional pkgs.stdenv.isLinux pkgs.util-linux;
            text = ''
              set +x
              export ANDROID_HOME=${sdkRoot}
              export JAVA_HOME=${jdk.home}
              export LC_ALL=C GIT_NO_REPLACE_OBJECTS=1 GH_PROMPT_DISABLED=1
              export RELEASE_SIGNER=${pkgs.lib.getExe signRelease}
              exec ${pkgs.python3}/bin/python3 -I ${./tools}/release.py ${command} "$@"
            '';
          };
          ship = pkgs.writeShellApplication {
            name = "ship";
            runtimeInputs = [ pkgs.coreutils pkgs.git ] ++ map releaseCommand
              [ "prepare-release" "release-preflight" "release-tag" "release" "publish" ];
            text = builtins.readFile ./tools/ship.sh;
          };
          app = program: { type = "app"; inherit program; };
        in
        {
          packages.default = apk;
          packages.unsigned-release = unsignedRelease;
          checks.unsigned-release = unsignedRelease;
          checks.android = apk.overrideAttrs { doCheck = true; };
          devShells.default = shell;
          devShells.ci = shell;
          apps = pkgs.lib.genAttrs [ "prepare-release" "release-tag" "release" "publish" ]
            (command: app (pkgs.lib.getExe (releaseCommand command))) // {
            ship = app (pkgs.lib.getExe ship);
            sign-release = app (pkgs.lib.getExe signRelease);
            install = app (pkgs.lib.getExe install);
            test-device = app (pkgs.lib.getExe testDevice);
            update-deps = app (toString apk.mitmCache.updateScript);
          };
        };
      outputs = nixpkgs.lib.genAttrs systems forSystem;
    in
    nixpkgs.lib.genAttrs [ "packages" "checks" "devShells" "apps" ]
      (name: builtins.mapAttrs (_: system: system.${name}) outputs);
}
