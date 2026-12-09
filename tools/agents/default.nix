{ pkgs, agents, codex, tools, env, archive, deps }:
let
  c = agents.internals.jail.combinators;
  jailed = agents.makeJailedAgent {
    name = "peerunlock-android-codex";
    pkg = codex;
    env = env // {
      SSL_CERT_FILE = "/etc/ssl/certs/ca-certificates.crt";
      GRADLE_OPTS = env.GRADLE_OPTS + " -Dorg.gradle.project.unsignedDebug=true";
    };
    extraPkgs = tools;
    configPaths = [ ];
    extraReadonlyDirs = [ (toString archive) ];
    # Share only the launcher's private pasta network. DNS reaches the host
    # resolver through pasta's DNS forward, including on systemd-resolved hosts.
    baseJailOptions = [
      (c.share-ns "net")
      c.time-zone
      (c.write-text "/etc/resolv.conf" "nameserver 169.254.1.53\n")
      (c.ro-bind "${pkgs.cacert}/etc/ssl/certs/ca-bundle.crt" "/etc/ssl/certs/ca-certificates.crt")
    ];
    extraJailOptions = [
      # Include the Maven cache closure because its entries are store symlinks.
      (c.bind-pkg (toString deps) deps)
      (c.rw-bind (c.noescape ''"$HOME/.local/share/peerunlock-android-agent/codex"'') (c.noescape ''"$HOME/.codex"''))
      (c.rw-bind (c.noescape ''"$HOME/.local/share/peerunlock-android-agent/gradle-caches"'') (c.noescape ''"$HOME/.gradle/caches"''))
      # direnv may cache environment variables from outside the jail.
      (c.defer (c.unsafe-add-raw-args ''--tmpfs "$PWD/.direnv"''))
    ];
  };
in pkgs.writeShellApplication {
  name = "peerunlock-android-agent";
  runtimeInputs = [ pkgs.coreutils pkgs.git pkgs.gnugrep ];
  text = ''
    root=$(git rev-parse --show-toplevel)
    cd "$root"
    if ! git ls-files --error-unmatch settings.gradle.kts >/dev/null ||
       ! grep -Fxq 'rootProject.name = "peerunlock-android"' settings.gradle.kts; then
      echo "Launch the agent from the PeerUnlock Android checkout." >&2
      exit 1
    fi
    umask 077
    agentState="$HOME/.local/share/peerunlock-android-agent"
    mkdir -p "$agentState/codex" "$agentState/gradle-caches"
    exec ${pkgs.passt}/bin/pasta --config-net --no-map-gw --dns-forward 169.254.1.53 \
      -t none -u none -T none -U none -- ${jailed}/bin/peerunlock-android-codex "$@"
  '';
}
