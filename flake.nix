{
  description = "PeerUnlock Android application";
  inputs.nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";

  outputs = { self, nixpkgs }:
    let
      systems = [ "x86_64-linux" "aarch64-darwin" ];
      forSystem = system:
        let
          pkgs = import nixpkgs {
            inherit system;
            config = { allowUnfree = true; android_sdk.accept_license = true; };
          };
          jdk = pkgs.jdk17;
          gradle = assert pkgs.gradle_8.version == "8.14.8"; pkgs.gradle_8.override { java = jdk; };
          sdk = (pkgs.androidenv.composeAndroidPackages {
            platformVersions = [ "35" ];
            buildToolsVersions = [ "35.0.0" ];
            cmdLineToolsVersion = "16.0";
            platformToolsVersion = "37.0.3";
            toolsVersion = null;
          }).androidsdk;
          sdkRoot = "${sdk}/libexec/android-sdk";
          archive = pkgs.fetchurl {
            url = "https://github.com/peerunlock/peerunlock/releases/download/v0.1.2/peerunlock-mobile-v0.1.2-android.tar.gz";
            hash = "sha256-Q7EduoD+klDKjdItPHjHWFD4TJyFmLLRKuiuI6qr+/M=";
          };
          tools = [ jdk gradle sdk ];
          env = {
            ANDROID_HOME = sdkRoot;
            JAVA_HOME = jdk.home;
            GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${sdkRoot}/build-tools/35.0.0/aapt2";
            PEERUNLOCK_MOBILE_ARCHIVE = toString archive;
          };
          apk = pkgs.callPackage ./package.nix { inherit gradle tools env; };
          devEnv = env // { PEERUNLOCK_MAVEN_CACHE = toString apk.mitmCache; };
          install = pkgs.callPackage ./nix/install.nix { inherit apk sdkRoot jdk; };
          app = program: { type = "app"; inherit program; };
        in
        {
          packages.default = apk;
          checks.android = apk;
          devShells.default = pkgs.mkShell (devEnv // { packages = tools; });
          apps = {
            install = app (pkgs.lib.getExe install);
            update-deps = app (toString apk.mitmCache.updateScript);
          } // pkgs.lib.optionalAttrs (system == "x86_64-linux") {
            # The optional agent's flake and lock stay outside the package/check graph.
            agent = app (pkgs.lib.getExe (pkgs.writeShellApplication {
              name = "launch-android-agent";
              runtimeInputs = [ pkgs.nix ];
              text = ''exec nix run 'path:${self.outPath}?dir=tools/agents' -- "$@"'';
            }));
          };
        };
      outputs = nixpkgs.lib.genAttrs systems forSystem;
    in
    nixpkgs.lib.genAttrs [ "packages" "checks" "devShells" "apps" ]
      (name: builtins.mapAttrs (_: system: system.${name}) outputs);
}
