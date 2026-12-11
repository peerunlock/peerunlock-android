"""Run after Gradle assembleDebug assembleDebugAndroidTest. All adb calls go to a fixture."""
import os
import shutil
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
APK = ROOT / "build/outputs/apk/debug/peerunlock-android-debug-unsigned.apk"
TEST_APK = ROOT / "build/outputs/apk/androidTest/debug/peerunlock-android-debug-androidTest.apk"
HELPER = ROOT / "tools/install-development.sh"
CLASS = "org.peerunlock.android.StatusCancellationTest"
RUNNER = "org.peerunlock.android.test/androidx.test.runner.AndroidJUnitRunner"
PASS = "INSTRUMENTATION_STATUS_CODE: 0\nINSTRUMENTATION_RESULT: stream=\nOK (1 test)\nINSTRUMENTATION_CODE: -1\n"

# Accept only the device operations allowed by the workflow. Check real signatures on install.
ADB = r'''
set -eu
echo "$*" >> "$FIXTURE/calls"
if [[ $* == get-serialno ]]; then
  if [[ ${MULTIPLE:-} && -z ${ANDROID_SERIAL:-} ]]; then exit 1; fi
  echo "${ANDROID_SERIAL:-one}"
  exit 0
fi
[[ $1 == -s && $2 == "${ANDROID_SERIAL:-one}" ]]
shift 2
case "$1" in
  install)
    [[ $2 == -r ]]
    if [[ $# == 3 && ${3##*/} == peerunlock.apk ]]; then
      package=app
    elif [[ $# == 4 && $3 == -t && ${4##*/} == instrumentation.apk ]]; then
      package=test
    else
      exit 70
    fi
    "$REAL_SIGNER" verify --print-certs "${!#}" > "$FIXTURE/current"
    if [[ -f "$FIXTURE/$package.cert" ]] && ! cmp -s "$FIXTURE/current" "$FIXTURE/$package.cert"; then
      echo 'Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: signatures do not match]'
      exit 1
    fi
    cp "$FIXTURE/current" "$FIXTURE/$package.cert"
    echo Success ;;
  shell)
    [[ $* == "shell am instrument -w -r ${FILTER:-}$RUNNER" ]]
    cat "$FIXTURE/report"
    exit "${ADB_EXIT:-0}" ;;
  *) exit 71 ;;
esac
'''


class DeviceWorkflow(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.sdk = self.root / "sdk"
        signer = Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0/apksigner"
        self.sdk.mkdir()
        (self.sdk / "build-tools").symlink_to(signer.parents[1], target_is_directory=True)
        adb = self.sdk / "platform-tools/adb"
        adb.parent.mkdir()
        adb.write_text("#!" + shutil.which("bash") + ADB)
        adb.chmod(0o700)
        self.env = dict(os.environ, XDG_DATA_HOME=str(self.root / "data"), FIXTURE=tmp.name,
                        REAL_SIGNER=str(signer), RUNNER=RUNNER, ANDROID_SERIAL="",
                        MULTIPLE="", FILTER="", ADB_EXIT="0")
        self.keydir = self.root / "data/peerunlock-android"
        self.calls = self.root / "calls"
        (self.root / "report").write_text(PASS)

    def invoke(self, *args, success=True, **env):
        self.calls.write_text("")
        result = subprocess.run(["bash", HELPER, self.sdk, APK, *args], env=self.env | env,
                                capture_output=True, text=True)
        self.assertEqual(success, result.returncode == 0, result.stdout + result.stderr)
        self.assertFalse(list(self.keydir.glob("peerunlock-install.*")))
        return self.calls.read_text().splitlines()

    def test_install_then_suite_and_class_reuse_identity(self):
        self.invoke("install")
        original = (self.keydir / "debug.keystore").read_bytes()
        calls = self.invoke("test-device", TEST_APK)
        self.assertEqual(4, len(calls))
        self.assertEqual(f"-s one shell am instrument -w -r {RUNNER}", calls[-1])
        calls = self.invoke("test-device", TEST_APK, CLASS, ANDROID_SERIAL="two", MULTIPLE="1",
                            FILTER=f"-e class {CLASS} ")
        self.assertEqual(f"-s two shell am instrument -w -r -e class {CLASS} {RUNNER}", calls[-1])
        self.assertEqual(original, (self.keydir / "debug.keystore").read_bytes())
        self.assertEqual((self.root / "app.cert").read_bytes(), (self.root / "test.cert").read_bytes())

    def test_selection_and_arguments_before_install(self):
        self.assertEqual(["get-serialno"], self.invoke("test-device", TEST_APK, MULTIPLE="1", success=False))
        self.assertEqual([], self.invoke("test-device", TEST_APK, "bad;command", success=False))
        self.assertFalse(self.keydir.exists())

    def test_certificate_rejection_stops_at_rejected_package(self):
        for package, installs in [("app", 1), ("test", 2)]:
            with self.subTest(package=package):
                cert = self.root / f"{package}.cert"
                cert.write_text("other signer")
                calls = self.invoke("test-device", TEST_APK, success=False)
                self.assertEqual(installs + 1, len(calls))
                self.assertEqual("other signer", cert.read_text())
                cert.unlink()

    def test_runner_failures(self):
        for report, adb_exit in [
            ("INSTRUMENTATION_STATUS_CODE: -2\nFAILURES!!!\nINSTRUMENTATION_CODE: -1\n", "0"),
            ("INSTRUMENTATION_RESULT: shortMsg=Process crashed.\nINSTRUMENTATION_CODE: 0\n", "0"),
            ("OK (0 tests)\nINSTRUMENTATION_CODE: -1\n", "0"),
            (PASS.split("INSTRUMENTATION_CODE")[0], "0"),
            (PASS, "1"),
        ]:
            with self.subTest(report=report, adb_exit=adb_exit):
                (self.root / "report").write_text(report)
                calls = self.invoke("test-device", TEST_APK, ADB_EXIT=adb_exit, success=False)
                self.assertEqual(f"-s one shell am instrument -w -r {RUNNER}", calls[-1])


if __name__ == "__main__":
    unittest.main()
