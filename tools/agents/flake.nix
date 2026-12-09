{
  description = "Optional coding agent for PeerUnlock Android";

  inputs = {
    project.url = "path:../..";
    nixpkgs.follows = "project/nixpkgs";

    llm-agents.url = "github:numtide/llm-agents.nix";

    jailed-agents = {
      url = "github:andersonjoseph/jailed-agents";
      inputs.llm-agents.follows = "llm-agents";
    };
  };

  outputs = { nixpkgs, project, jailed-agents, ... }: {
    packages = nixpkgs.lib.genAttrs [ "x86_64-linux" ] (system:
      let
        android = project.devShells.${system}.ci;

        jailedCodex = jailed-agents.lib.${system}.makeJailedCodex {
          extraPkgs = android.nativeBuildInputs;

          extraReadonlyDirs = [
            android.PEERUNLOCK_MOBILE_ARCHIVE
          ];

          env = {
            inherit (android)
              JAVA_HOME
              ANDROID_HOME
              GRADLE_OPTS
              PEERUNLOCK_MOBILE_ARCHIVE;
          };
        };
      in
      {
        default = jailedCodex;
        jailed-codex = jailedCodex;
      });
  };

  nixConfig = {
    extra-substituters = [ "https://cache.numtide.com" ];
    extra-trusted-public-keys = [
      "niks3.numtide.com-1:DTx8wZduET09hRmMtKdQDxNNthLQETkc/yaX7M4qK0g="
    ];
  };
}
