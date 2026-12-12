"""Offline release orchestration tests. No GitHub auth, Nix or release refs."""
import contextlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import release as r


class ReleaseTests(unittest.TestCase):
    def setUp(self):
        self.source = Path.cwd()
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.enterContext(contextlib.chdir(self.root))
        self.info = dict(version="1.2.3", source_commit="a" * 40, versionCode=7)
        self.tag = "v1.2.3"
        self.run_info = dict(databaseId=42, attempt=2, url=r.URL + "/actions/runs/42",
                             headBranch=self.tag, headSha="a" * 40, event="push",
                             status="completed", conclusion="success")

    def test_prepare_interruption_and_history(self):
        subprocess.run(["git", "clone", "--local", "--no-hardlinks", "--quiet", self.source, "checkout"], check=True)
        os.chdir("checkout")
        base = r.git("rev-parse", "HEAD")
        v = r.git("show", "HEAD:VERSION")
        prior = int(r.git("show", "HEAD:VERSION_CODE"))
        remote = {"refs/tags/v" + v: base}
        with self.assertRaisesRegex(ValueError, "already tagged"):
            r.prepare(v, remote)
        with self.assertRaisesRegex(ValueError, "Invalid release version"):
            r.version("1.00.0")
        requested = str(int(v.split(".")[0]) + 1) + ".0.0"
        Path("VERSION").write_text(requested + "\n")  # Interrupted between the two replacements.
        for _ in range(2):
            r.prepare(requested, remote)
            self.assertEqual(Path("VERSION_CODE").read_text(), f"{prior + 1}\n")

    def test_annotated_tag_resume_and_conflict(self):
        ref = "refs/tags/" + self.tag
        commit, oid = "a" * 40, "b" * 40
        remote = {ref: oid, ref + "^{}": commit}
        header = f"object {commit}\ntype commit\ntag {self.tag}\n\nannotation"
        with patch.object(r, "git", side_effect=[self.tag, oid, header, "tag", ""]) as git, \
             patch.object(r, "remote_refs", return_value=remote):
            r.checked_tag(self.tag, commit, {}, create=True)
            self.assertEqual(git.call_args.args[-1], f"{oid}:{ref}")
        for changed_commit, changed_remote in [(commit, remote | {ref: "c" * 40}), ("0" * 40, remote)]:
            with patch.object(r, "git", side_effect=[self.tag, oid, header, "tag"]), self.assertRaises(ValueError):
                r.checked_tag(self.tag, changed_commit, changed_remote, create=True)

    def test_ci_selection(self):
        for runs, error in [
            ([self.run_info | {"headSha": "b" * 40}], "Timed out"),
            ([self.run_info | {"headBranch": "main"}], "Timed out"),
            ([self.run_info | {"event": "workflow_dispatch"}], "Timed out"),
            ([self.run_info | {"url": "https://example.com"}], "identity"),
            ([self.run_info | {"conclusion": "failure"}], "CI failure"),
            ([self.run_info] * 2, "Ambiguous"),
        ]:
            with self.subTest(runs=runs), patch.object(r, "gh", return_value=json.dumps(runs)), \
                 patch.object(r.time, "monotonic", side_effect=[0, 1, 4000]), patch.object(r.time, "sleep"), \
                 self.assertRaisesRegex(ValueError, error):
                r.ci_run(self.info)
        with patch.object(r, "gh", return_value=json.dumps([self.run_info])) as gh:
            self.assertEqual(r.ci_run(self.info), self.run_info)
            self.assertIn("unsigned-release.yml", gh.call_args.args)
            self.assertIn(self.info["source_commit"], gh.call_args.args)

    def test_local_build_checkpoint(self):
        work = self.root
        apk = work / "local" / "peerunlock-1.2.3-unsigned.apk"
        apk.parent.mkdir()
        apk.write_bytes(b"local")
        with patch.object(r.subprocess, "run") as build:
            r.local_build(work, self.info)
            self.assertIn("--rebuild", build.call_args.args[0])
            self.assertIn("--builders", build.call_args.args[0])
            self.assertEqual(r.local_build(work, self.info), apk)
            self.assertEqual(build.call_count, 2)
            apk.write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError, "checkpoint"):
                r.local_build(work, self.info)

    def test_ci_bundle(self):
        ci = self.root / "bundle"
        ci.mkdir()
        name = "peerunlock-1.2.3-unsigned.apk"
        for path in (ci / name, Path(name), Path("flake.lock"), Path("package-deps.json")):
            path.write_bytes(b"fixture")
        (ci / "SHA256SUMS").write_text(r.sums(ci, [name]))
        provenance = (f"repository={r.REPO}\ncommit={'a' * 40}\nevent=push\nref=refs/tags/v1.2.3\n"
                      "version=1.2.3\ntag=v1.2.3\nversion_code=7\npackage=packages.x86_64-linux.unsigned-release\n"
                      "workflow_run=42/2\n" + r.sums(Path("."), ["flake.lock", "package-deps.json"]))
        proof = ci / "provenance.txt"
        proof.write_text(provenance)
        r.compare_ci(ci, Path(name), self.info, self.run_info)
        for old in ("commit=" + "a" * 40, "workflow_run=42/2", "ref=refs/tags/v1.2.3"):
            proof.write_text(provenance.replace(old, "wrong"))
            with self.assertRaisesRegex(ValueError, "provenance"):
                r.compare_ci(ci, Path(name), self.info, self.run_info)
        proof.write_text(provenance)
        (ci / name).write_bytes(b"CI difference")
        with self.assertRaisesRegex(ValueError, "checksum"):
            r.compare_ci(ci, Path(name), self.info, self.run_info)
        (ci / "SHA256SUMS").write_text(r.sums(ci, [name]))
        with self.assertRaisesRegex(ValueError, "Byte comparison"):
            r.compare_ci(ci, Path(name), self.info, self.run_info)

    def test_signing_boundary_and_interrupted_assembly(self):
        work = self.root / "state"
        work.mkdir()
        local = work / "unsigned.apk"
        local.write_bytes(b"independent build")
        info = self.info | {"release_tag": self.tag, "unsigned_apk_sha256": r.digest(local)}
        signed, _, manifest, _ = r.names(info)
        # Use a sibling of the checkout as the simulated external key path.
        checkout = self.root / "checkout"
        checkout.mkdir()
        os.chdir(checkout)
        key = self.root / "disposable.p12"

        def signing_process(args, *, env, check):
            self.assertTrue(check)
            self.assertEqual(args[:6], ["/fixture/unshare", "--user", "--map-current-user", "--net", "--", "signer"])
            self.assertEqual(args[args.index("--unsigned") + 1], local)
            self.assertEqual(set(env), {"PATH", "HOME", "LC_ALL"})
            self.assertTrue(Path(env["HOME"]).is_relative_to(work))
            dest = args[-1]
            dest.mkdir()
            (dest / signed).write_bytes(b"signed")
            (dest / manifest).write_text(json.dumps(info | {"signed_apk_sha256": r.digest(dest / signed)}))

        with patch.dict(os.environ, {"PEERUNLOCK_KEYSTORE": str(key), "RELEASE_SIGNER": "signer"}), \
             patch.object(r.shutil, "which", return_value="/fixture/unshare"), \
             patch.object(r.subprocess, "run", side_effect=signing_process) as sign, \
             patch.object(r, "verify_assets", side_effect=[ValueError("interrupted"), None, None]):
            with self.assertRaisesRegex(ValueError, "interrupted"):
                r.release(work, local, info)
            self.assertFalse((work / "assets").exists())
            r.release(work, local, info)
            r.release(work, local, info)
            sign.assert_called_once()
            r.members(work / "assets", r.names(info))

    def test_asset_metadata(self):
        info = self.info | {"release_tag": self.tag}
        signed, unsigned, manifest, sums = r.names(info)
        for name in (signed, unsigned):
            Path(name).write_bytes(b"APK fixture")
        Path(manifest).write_text(json.dumps(info | {"source_commit": "wrong"}))
        Path(sums).write_text(r.sums(self.root, [signed, unsigned, manifest]))
        with self.assertRaisesRegex(ValueError, "metadata"):
            r.verify_assets(self.root, Path(unsigned), info)

    def test_publication_requires_repository_immutability(self):
        for response in ('{"enabled": false}', '{}', '{"enabled": "true"}', subprocess.CalledProcessError(1, "gh")):
            with self.subTest(response=response), patch.object(r, "github_output", side_effect=[response]) as api, \
                 patch.object(r, "gh") as release_command:
                with self.assertRaises((ValueError, subprocess.CalledProcessError)):
                    r.publish(self.root, self.info, False)
                api.assert_called_once_with("api", "--hostname", "github.com",
                                            "repos/peerunlock/peerunlock-android/immutable-releases")
                release_command.assert_not_called()

    def test_mutable_published_release(self):
        info = self.info | {"release_tag": self.tag}
        view = dict(tagName=self.tag, databaseId=11, isDraft=False, isImmutable=False,
                    assets=[dict(name=name, state="uploaded") for name in r.names(info)])
        with self.assertRaisesRegex(ValueError, "published release is immutable"):
            r.uploaded(view, info, False, 11)

    def test_publish_and_resume(self):
        info = self.info | {"release_tag": self.tag, "ci_run_url": self.run_info["url"]}
        for name in r.names(info):
            Path(name).write_bytes(name.encode())
        remote = {}
        view = None
        interrupt = True

        def github(kind, op, tag, *args, **kwargs):
            nonlocal view, interrupt
            self.assertEqual((kind, tag), ("release", self.tag))
            if op == "view":
                self.assertIn("isImmutable", args[1].split(","))
                if view is None:
                    raise subprocess.CalledProcessError(1, "gh", stderr="release not found\n")
                return json.dumps(view | {"assets": [dict(name=n, id=n, state="uploaded") for n in remote]})
            if op == "create":
                self.assertIn("--verify-tag", args)
                self.assertIsNone(view)
                view = dict(tagName=tag, databaseId=11, isDraft=True, url="published")
            elif op == "upload":
                for path in args:
                    self.assertNotIn(path.name, remote)
                    remote[path.name] = path.read_bytes()
                    if interrupt:
                        interrupt = False
                        raise TimeoutError("interrupted")
            elif op == "download":
                dest = Path(args[1])
                for name in args[3::2]:
                    (dest / name).write_bytes(remote[name])
            elif op == "edit":
                self.assertEqual(args, ("--draft=false",))
                view.update(isDraft=False, isImmutable=True)
            else:
                self.fail(op)

        with patch.object(r, "github_output", return_value='{"enabled": true}'), patch.object(r, "gh", side_effect=github), \
             patch.object(r, "remote_refs"), patch.object(r, "checked_tag"):
            with self.assertRaises(TimeoutError):
                r.publish(self.root, info, False)
            with self.assertRaisesRegex(ValueError, "resume-draft"):
                r.publish(self.root, info, False)
            name = next(iter(remote))
            remote[name] = b"different uploaded bytes"
            with self.assertRaisesRegex(ValueError, "Byte comparison"):
                r.publish(self.root, info, True)
            self.assertTrue(view["isDraft"])
            remote[name] = Path(name).read_bytes()
            remote["unexpected"] = b"extra"
            with self.assertRaisesRegex(ValueError, "Unexpected release assets"):
                r.publish(self.root, info, True)
            del remote["unexpected"]
            r.publish(self.root, info, True)
            self.assertEqual(set(remote), set(r.names(info)))
            self.assertFalse(view["isDraft"])
            with self.assertRaisesRegex(ValueError, "already published"):
                r.publish(self.root, info, True)


if __name__ == "__main__":
    unittest.main()
