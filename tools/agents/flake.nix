{
  description = "Optional PeerUnlock Android coding jail";
  inputs = {
    project.url = "path:../..";
    nixpkgs.follows = "project/nixpkgs";
    llm-agents.url = "github:numtide/llm-agents.nix";
    jailed-agents.url = "github:andersonjoseph/jailed-agents";
    jailed-agents.inputs.llm-agents.follows = "llm-agents";
  };

  outputs = { nixpkgs, project, llm-agents, jailed-agents, ... }:
    let
      system = "x86_64-linux";
      pkgs = nixpkgs.legacyPackages.${system};
      shell = project.devShells.${system}.default;
      launcher = import ./default.nix {
        inherit pkgs;
        tools = shell.nativeBuildInputs;
        archive = shell.PEERUNLOCK_MOBILE_ARCHIVE;
        deps = shell.PEERUNLOCK_MAVEN_CACHE;
        env = {
          inherit (shell) JAVA_HOME ANDROID_HOME GRADLE_OPTS
            PEERUNLOCK_MOBILE_ARCHIVE PEERUNLOCK_MAVEN_CACHE;
        };
        agents = jailed-agents.lib.${system};
        codex = llm-agents.packages.${system}.codex;
      };
    in {
      apps.${system}.default = { type = "app"; program = pkgs.lib.getExe launcher; };
    };
}
