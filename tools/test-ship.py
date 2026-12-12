"""Interactive ship tests in a temporary clone. All remote and release writes are simulated."""
import os
from pathlib import Path
import pty
import select
import shlex
import shutil
import signal
import subprocess
import sys
import tempfile
import termios
import unittest


SOURCE = Path(__file__).resolve().parents[1]
GIT = shutil.which("git")
BASH = shutil.which("bash")
TOKEN = "github_pat_disposable_test_value"
COMMIT_PROMPT = "push main? Type yes to continue: "
TOKEN_PROMPT = "token (hidden): "
PUBLISH_PROMPT = "peerunlock/peerunlock-android? Type yes to continue: "


class ShipHelpTests(unittest.TestCase):
    def test_help_without_terminal_credentials_or_checkout(self):
        with tempfile.TemporaryDirectory() as empty:
            for flag in ("--help", "-h"):
                with self.subTest(flag=flag):
                    result = subprocess.run([BASH, SOURCE / "tools/ship.sh", flag], cwd=empty,
                                            env={"HOME": empty, "PATH": empty}, stdin=subprocess.DEVNULL,
                                            capture_output=True, text=True, timeout=5)
                    self.assertEqual(result.returncode, 0, result.stderr)
                    self.assertEqual(result.stderr, "")
                    self.assertIn("ship VERSION [--keystore PATH]", result.stdout)
                    self.assertIn("confirm publication", result.stdout)


class ShipTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.checkout = self.root / "checkout"
        # Replay the existing metadata-only transition using its existing objects.
        # No fixture needs to create a commit, tag or network remote.
        self.version = "0.2.0"
        candidate = subprocess.check_output(
            [GIT, "rev-parse", "v0.2.0^{commit}"], cwd=SOURCE, text=True).strip()
        subprocess.run([GIT, "clone", "-q", "--local", "--no-hardlinks", "--no-tags", str(SOURCE), self.checkout], check=True)
        self.git("switch", "-q", "-C", "main", candidate + "^")
        self.git("remote", "set-url", "origin", "git@github.com:peerunlock/peerunlock-android.git")
        (self.root / "remote-main").write_text(self.git("rev-parse", "HEAD") + "\n")
        self.key = self.root / "disposable key.p12"
        self.env = dict(os.environ, PATH=f"{self.bin}:{os.environ['PATH']}", FIXTURE=str(self.root),
                        REAL_GIT=GIT, CANDIDATE=candidate, GIT_CONFIG_GLOBAL=os.devnull,
                        TAG_OBJECT=subprocess.check_output([GIT, "rev-parse", "refs/tags/v0.2.0"],
                                                           cwd=SOURCE, text=True).strip(),
                        XDG_STATE_HOME=str(self.root / "state"),
                        GIT_CONFIG_NOSYSTEM="1", GIT_ALLOW_PROTOCOL="file", GH_TOKEN="ambient", GITHUB_TOKEN="ambient",
                        token="exported-before-ship", PEERUNLOCK_KEYSTORE=str(self.key))

        self.script("git", '''
[[ ! -v GH_TOKEN && ! -v GITHUB_TOKEN && ! -v token ]]
if [[ $1 == --no-replace-objects ]]; then shift; fi
if [[ $1 == -c && $2 == push.followTags=false ]]; then shift 2; fi
case $1 in
    fetch) [[ "$*" == 'fetch --tags origin refs/heads/main' ]] ;;
    ls-remote)
        echo "$(<"$FIXTURE/remote-main") refs/heads/main"
        if [[ -e $FIXTURE/tagged ]]; then
            echo "$TAG_OBJECT refs/tags/v0.2.0"
            echo "$CANDIDATE refs/tags/v0.2.0^{}"
        fi ;;
    commit)
        [[ "$*" == 'commit --only -m Prepare v0.2.0 -- VERSION VERSION_CODE' ]]
        echo commit >> "$FIXTURE/log"
        "$REAL_GIT" reset -q --mixed "$CANDIDATE" ;;
    push)
        [[ "$*" == "push origin $CANDIDATE:refs/heads/main" ]]
        echo push >> "$FIXTURE/log"
        if [[ -e $FIXTURE/fail-push ]]; then exit 43; fi
        echo "$CANDIDATE" > "$FIXTURE/remote-main" ;;
    tag)
        [[ "$*" == 'tag --list v0.2.0' ]]
        if [[ -e $FIXTURE/tagged ]]; then echo v0.2.0; fi ;;
    rev-parse)
        if [[ ${2:-} == 'refs/tags/v0.2.0^{commit}' ]]; then echo "$CANDIDATE"
        elif [[ ${2:-} == refs/tags/v0.2.0 ]]; then echo "$TAG_OBJECT"
        else exec "$REAL_GIT" "$@"; fi ;;
    branch|cat-file|diff|remote|show|status) exec "$REAL_GIT" "$@" ;;
    *) exit 99 ;;
esac
''')
        for name in ("prepare-release", "release-preflight"):
            self.script(name, f'echo {name} >> "$FIXTURE/log"\n'
                        f'exec {shlex.quote(sys.executable)} -I {shlex.quote(str(SOURCE / "tools/release.py"))} '
                        f'{name} "$@"')
        # The real preflight invokes this executable with a private home and no
        # executable search path. Use only shell builtins in the simulated CLI.
        self.script("gh", f'''
[[ $GH_TOKEN == {TOKEN} && ! -v GITHUB_TOKEN && ! -v FIXTURE && ! -v token ]]
[[ $HOME == "$GH_CONFIG_DIR" && -d $HOME && $PATH == /nonexistent ]]
[[ "$*" != *"$GH_TOKEN"* ]]
case "$*" in
    'api --hostname github.com repos/peerunlock/peerunlock-android') echo '{{"full_name":"peerunlock/peerunlock-android"}}' ;;
    *'/actions/workflows/unsigned-release.yml') echo '{{"state":"active"}}' ;;
    *'/immutable-releases')
        if [[ -e ../mutable ]]; then echo '{{"enabled":false}}'; else echo '{{"enabled":true}}'; fi ;;
    'release view '*)
        if [[ -e ../draft ]]; then echo '{{"isDraft":true}}'
        else echo 'release not found' >&2; exit 1; fi ;;
    *) exit 99 ;;
esac
''')
        self.script("release-tag", '''
[[ ! -v GH_TOKEN && ! -v GITHUB_TOKEN && ! -v token ]]
echo tag >> "$FIXTURE/log"
: > "$FIXTURE/tagged"
''')
        self.script("release", f'''
[[ $GH_TOKEN == {TOKEN} && ! -v token ]]
echo release >> "$FIXTURE/log"
printf '%s' "$PEERUNLOCK_KEYSTORE" > "$FIXTURE/key-path"
echo verified > "$FIXTURE/checkpoint"
if [[ -e $FIXTURE/fail ]]; then exit 42; fi
''')
        self.script("publish", f'''
[[ $GH_TOKEN == {TOKEN} && ! -v token && $# == 1 ]]
echo publish >> "$FIXTURE/log"
echo "https://github.com/peerunlock/peerunlock-android/releases/tag/v$1"
''')

    def git(self, *args):
        return subprocess.check_output([GIT, *args], cwd=self.checkout, text=True).strip()

    def script(self, name, body):
        path = self.bin / name
        path.write_text(f"#!{BASH}\nset -eu\n" + body)
        path.chmod(0o700)

    def ship(self, dialog, *args):
        master, slave = pty.openpty()
        self.addCleanup(os.close, master)
        self.addCleanup(os.close, slave)
        with subprocess.Popen([BASH, "-x", SOURCE / "tools/ship.sh", self.version, *args],
                              env=self.env, cwd=self.checkout, stdin=slave, stdout=slave, stderr=slave) as proc:
            transcript = b""
            offset = 0
            try:
                for prompt, answer in dialog:
                    while prompt.encode() not in transcript[offset:]:
                        self.assertTrue(select.select([master], [], [], 5)[0], transcript.decode())
                        transcript += os.read(master, 8192)
                    offset = len(transcript)
                    if prompt == TOKEN_PROMPT:
                        self.assertFalse(termios.tcgetattr(slave)[3] & termios.ECHO)
                    if callable(answer):
                        answer = answer()
                    if answer is None:
                        proc.send_signal(signal.SIGTERM)
                    else:
                        os.write(master, (answer + "\n").encode())
                status = proc.wait(timeout=10)
                while select.select([master], [], [], 0)[0]:
                    transcript += os.read(master, 8192)
            finally:
                if proc.poll() is None:
                    proc.kill()
        self.assertNotIn(TOKEN.encode(), transcript)
        return status, transcript.decode()

    def events(self):
        log = self.root / "log"
        return log.read_text().splitlines() if log.exists() else []

    def test_sequence_and_keystore_override(self):
        key = self.root / "explicit key"
        status, out = self.ship([(COMMIT_PROMPT, "yes"), (TOKEN_PROMPT, TOKEN), (PUBLISH_PROMPT, "yes")],
                                "--keystore", str(key))
        self.assertEqual(status, 0, out)
        self.assertIn("releases/tag/v0.2.0", out)
        self.assertEqual(self.events(), ["prepare-release", "commit", "push", "release-preflight",
                                         "tag", "release", "publish"])
        self.assertEqual((self.root / "key-path").read_text(), str(key))

    def test_decline_preparation_and_retry_then_decline_publication(self):
        self.assertNotEqual(self.ship([(COMMIT_PROMPT, "no")])[0], 0)
        self.assertEqual(self.events(), ["prepare-release"])
        self.assertEqual((self.checkout / "VERSION").read_text().strip(), self.version)
        status, out = self.ship([(COMMIT_PROMPT, "yes"), (TOKEN_PROMPT, TOKEN), (PUBLISH_PROMPT, "no")])
        self.assertNotEqual(status, 0, out)
        self.assertEqual(self.events()[-1], "release")
        self.assertTrue((self.root / "checkpoint").exists())
        self.assertEqual((self.root / "key-path").read_text(), str(self.key))

    def test_unrelated_change_during_confirmation(self):
        def edit():
            (self.checkout / "README.md").write_text("unrelated")
            self.git("add", "README.md")
            return "yes"

        self.assertNotEqual(self.ship([(COMMIT_PROMPT, edit)])[0], 0)
        self.assertEqual(self.events(), ["prepare-release"])
        self.assertNotEqual(self.ship([])[0], 0)
        self.assertEqual(self.events(), ["prepare-release"])

    def test_retry_metadata_commit_after_failed_push(self):
        (self.root / "fail-push").touch()
        status, out = self.ship([(COMMIT_PROMPT, "yes")])
        self.assertEqual(status, 43, out)
        self.assertEqual(self.events(), ["prepare-release", "commit", "push"])
        (self.root / "fail-push").unlink()
        status, out = self.ship([(TOKEN_PROMPT, TOKEN), (PUBLISH_PROMPT, "yes")])
        self.assertEqual(status, 0, out)
        self.assertEqual(self.events().count("commit"), 1)
        self.assertEqual(self.events()[-1], "publish")

    def test_requires_main_and_official_ssh_origin(self):
        self.git("switch", "--quiet", "--detach")
        self.assertNotEqual(self.ship([])[0], 0)
        self.assertEqual(self.events(), [])
        self.git("switch", "--quiet", "main")
        self.git("remote", "set-url", "--push", "origin", "https://github.com/peerunlock/peerunlock-android")
        status, out = self.ship([])
        self.assertNotEqual(status, 0)
        self.assertIn("ship requires SSH", out)
        self.assertEqual(self.events(), ["prepare-release"])

    def test_preflight_refuses_mutable_or_existing_draft(self):
        (self.root / "mutable").touch()
        status, out = self.ship([(COMMIT_PROMPT, "yes"), (TOKEN_PROMPT, TOKEN)])
        self.assertNotEqual(status, 0)
        self.assertIn("Cannot confirm immutable releases", out)
        (self.root / "mutable").unlink()
        (self.root / "draft").touch()
        status, out = self.ship([(TOKEN_PROMPT, TOKEN)])
        self.assertNotEqual(status, 0)
        self.assertIn("--resume-draft", out)
        self.assertNotIn("tag", self.events())

    def test_failure_checkpoint_and_tagged_retry(self):
        del self.env["PEERUNLOCK_KEYSTORE"]
        (self.root / "fail").touch()
        status, out = self.ship([(COMMIT_PROMPT, "yes"), ("keystore path: ", str(self.key)), (TOKEN_PROMPT, TOKEN)])
        self.assertEqual(status, 42, out)
        self.assertEqual(self.events()[-1], "release")
        self.assertEqual((self.root / "checkpoint").read_text(), "verified\n")
        self.assertEqual((self.root / "key-path").read_text(), str(self.key))
        (self.root / "fail").unlink()
        status, out = self.ship([(TOKEN_PROMPT, TOKEN), (PUBLISH_PROMPT, "yes")], "--keystore", str(self.key))
        self.assertEqual(status, 0, out)
        self.assertEqual(self.events().count("commit"), 1)
        self.assertEqual(self.events()[-1], "publish")

    def test_interrupt_at_publication(self):
        status, out = self.ship([(COMMIT_PROMPT, "yes"), (TOKEN_PROMPT, TOKEN), (PUBLISH_PROMPT, None)])
        self.assertEqual(status, 143, out)
        self.assertNotIn("publish", self.events())
        self.assertTrue((self.root / "checkpoint").exists())

    def test_real_release_environment_through_local_build(self):
        self.script("release", f'exec {shlex.quote(sys.executable)} -I '
                    f'{shlex.quote(str(SOURCE / "tools/release.py"))} release "$@"')
        self.script("nix", '''
[[ $1 == build && ! -v GH_TOKEN && ! -v GITHUB_TOKEN && ! -v token ]]
echo isolated-build >> "$FIXTURE/log"
exit 42
''')
        status, out = self.ship([(COMMIT_PROMPT, "yes"), (TOKEN_PROMPT, TOKEN)])
        self.assertNotEqual(status, 0, out)
        self.assertEqual(self.events()[-1], "isolated-build", out)

    def test_invalid_token_cannot_use_ambient_session(self):
        status, out = self.ship([(COMMIT_PROMPT, "yes"), (TOKEN_PROMPT, " ")])
        self.assertNotEqual(status, 0)
        self.assertIn("Expected a fine-grained GitHub token", out)
        self.assertEqual(self.events()[-1], "release-preflight")


if __name__ == "__main__":
    unittest.main()
