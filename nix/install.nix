{ writeShellApplication, coreutils, gawk, jdk, sdkRoot, apk, testDevice ? false }:

writeShellApplication {
  name = if testDevice then "test-peerunlock-device" else "install-peerunlock";
  runtimeInputs = [ coreutils gawk jdk ];
  text = ''
    export JAVA_HOME=${jdk.home}
    set -- "${sdkRoot}" "${apk}/peerunlock-debug.apk" \
      ${if testDevice then ''test-device "${apk}/instrumentation.apk"'' else "install"} "$@"
    ${builtins.readFile ../tools/install-development.sh}
  '';
}
