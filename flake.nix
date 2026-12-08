{
  description = "PeerUnlock Android application development shell";
  inputs.nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";

  outputs = { nixpkgs, ... }: {
    devShells = nixpkgs.lib.genAttrs [ "x86_64-linux" "aarch64-darwin" ] (system:
      let
        pkgs = import nixpkgs {
          inherit system;
          config = { allowUnfree = true; android_sdk.accept_license = true; };
        };
        sdk = (pkgs.androidenv.composeAndroidPackages {
          platformVersions = [ "35" ];
          buildToolsVersions = [ "35.0.0" ];
          cmdLineToolsVersion = "16.0";
          platformToolsVersion = "37.0.3";
        }).androidsdk;
        androidHome = "${sdk}/libexec/android-sdk";
      in {
        default = pkgs.mkShell {
          packages = [ pkgs.jdk17 sdk ];
          JAVA_HOME = pkgs.jdk17.home;
          ANDROID_HOME = androidHome;
          shellHook = ''
            export PATH="$ANDROID_HOME/platform-tools:$PATH"
            export GRADLE_OPTS="''${GRADLE_OPTS:-} -Dorg.gradle.project.android.aapt2FromMavenOverride=$ANDROID_HOME/build-tools/35.0.0/aapt2"
          '';
        };
      });
  };
}
