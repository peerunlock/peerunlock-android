"""Exercise local signing using a qualified APK and a temporary PKCS#12."""
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import pty
import secrets
import select
import subprocess
import sys
import tempfile
import termios
import unittest
from argparse import Namespace
from unittest.mock import patch
from zipfile import ZipFile

tools = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("sign_release", tools / "sign-release.py")
signing = importlib.util.module_from_spec(spec)
spec.loader.exec_module(signing)


class ReleaseTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp = tempfile.TemporaryDirectory(prefix="signing test ")
        cls.addClassCleanup(cls.temp.cleanup)
        cls.work = Path(cls.temp.name)
        cls.password = secrets.token_hex(24)
        cls.key = cls.work / "disposable.p12"
        store = ["-keystore", cls.key, "-storetype", "PKCS12", "-alias", "peerunlock-release",
                 "-storepass:env", "DISPOSABLE_PASSWORD"]
        env = dict(os.environ, DISPOSABLE_PASSWORD=cls.password)
        cert = cls.work / "certificate.der"
        for args in (["-genkeypair", "-keyalg", "RSA", "-keysize", "4096",
                      "-sigalg", "SHA256withRSA", "-validity", "12000", "-dname", "CN=Disposable"],
                     ["-exportcert", "-file", cert]):
            subprocess.run(["keytool", *args, *store], check=True, env=env)
        cls.pin = hashlib.sha256(cert.read_bytes()).hexdigest()
        (cls.work / "certificate.sha256").write_text(cls.pin + "\n")
        cls.signer = Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0/apksigner"
        cls.args = Namespace(keystore=cls.key, unsigned=fixture, unsigned_sha256=signing.digest(fixture),
                             source_commit=commit, output_dir=cls.work / "assets")

    def run_release(self, password=None, **overrides):
        args = Namespace(**(vars(self.args) | overrides))
        with patch.object(sys.stdin, "isatty", return_value=True), \
             patch.object(signing.getpass, "getpass", return_value=password or self.password):
            signing.release(args, tools / "verify-apk.sh", self.work)

    def test_sign_and_verify(self):
        # Exercise the CLI on a real terminal, including echo suppression.
        master, slave = pty.openpty()
        self.addCleanup(os.close, master)
        self.addCleanup(os.close, slave)
        assets = self.args.output_dir
        with subprocess.Popen([sys.executable, "-I", tools / "sign-release.py", tools / "verify-apk.sh",
                               self.work, "--unsigned", fixture, "--keystore", self.key,
                               "--unsigned-sha256", self.args.unsigned_sha256, "--source-commit", commit,
                               "--output-dir", assets], stdin=slave, stderr=slave, stdout=slave,
                              start_new_session=True) as proc:
            try:
                transcript = b""
                while b"PKCS#12 password: " not in transcript:
                    self.assertTrue(select.select([master], [], [], 30)[0], "Missing signing prompt")
                    transcript += os.read(master, 8192)
                self.assertFalse(termios.tcgetattr(slave)[3] & termios.ECHO)
                os.write(master, self.password.encode() + b"\n")
                self.assertEqual(proc.wait(timeout=60), 0)
            finally:
                if proc.poll() is None:
                    proc.kill()
        info = json.loads((assets / "build.json").read_text())
        signed = assets / f"peerunlock-android-v{info['version']}.apk"
        self.assertEqual(info["signed_apk_sha256"], signing.digest(signed))
        self.assertEqual(info["unsigned_apk_sha256"], signing.digest(fixture))
        self.assertEqual(info["signing_certificate_sha256"], self.pin)
        self.assertEqual(info["source_commit"], commit)
        subprocess.run(["sha256sum", "-c", "SHA256SUMS"], cwd=assets, check=True)
        payload = signing.inventory(fixture)
        with self.assertRaisesRegex(ValueError, "Unexpected signing certificate"):
            signing.verify_signed(self.signer, signed, "0" * 64, payload)
        # Change the input notice while keeping the signed file cryptographically valid.
        modified = self.work / "modified.apk"
        notice = "assets/peerunlock-mobile/licenses/NOTICE"
        with ZipFile(fixture) as source, ZipFile(modified, "w") as changed:
            for member in source.infolist():
                data = source.read(member)
                changed.writestr(member, data + b"changed" if member.filename == notice else data)
        with self.assertRaisesRegex(ValueError, "payload differs"):
            signing.verify_signed(self.signer, signed, self.pin, signing.inventory(modified))
        with self.assertRaises(subprocess.CalledProcessError):
            self.run_release(unsigned=signed, unsigned_sha256=signing.digest(signed),
                             output_dir=self.work / "resigned")
        self.assertFalse((self.work / "resigned").exists())

    def test_wrong_password_cleanup(self):
        before = set(self.work.iterdir())
        original = signing.digest(fixture)
        with self.assertRaises(subprocess.CalledProcessError):
            self.run_release(password="incorrect", output_dir=self.work / "failed")
        self.assertEqual(set(self.work.iterdir()), before)
        self.assertEqual(signing.digest(fixture), original)

    def test_existing_output(self):
        target = self.work / "existing"
        target.write_bytes(b"preserve")
        with self.assertRaisesRegex(ValueError, "already exists"):
            self.run_release(output_dir=target)
        self.assertEqual(target.read_bytes(), b"preserve")

    def test_version_mismatch(self):
        info = signing.provenance(commit)
        with patch.object(signing, "provenance", return_value=info | {"versionCode": 1000000}), \
             self.assertRaises(subprocess.CalledProcessError):
            self.run_release(output_dir=self.work / "wrong-version")

    def test_duplicate_payload(self):
        archive = self.work / "duplicates.zip"
        with ZipFile(archive, "w") as apk:
            apk.writestr("classes.dex", "a")
            with self.assertWarns(UserWarning):
                apk.writestr("classes.dex", "b")
        with self.assertRaisesRegex(ValueError, "Ambiguous ZIP member"):
            signing.inventory(archive)


if __name__ == "__main__":
    fixture = Path(sys.argv.pop(1)).resolve()
    commit = sys.argv.pop(1)
    os.environ["LC_ALL"] = "C"
    unittest.main()
