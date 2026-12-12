"""Workstation release commands, run from the reviewed checkout root."""
import argparse
import fcntl
import getpass
import json
import os
from pathlib import Path
import platform
import re
import runpy
import shutil
import subprocess
import sys
import tempfile
import time
import warnings
from zipfile import BadZipFile

TOOLS = Path(__file__).resolve().parent
signing = runpy.run_path(str(TOOLS / "sign-release.py"))
require = signing["require"]
digest = signing["digest"]
REPO = "peerunlock/peerunlock-android"
URL = f"https://github.com/{REPO}"
VERSION = r"(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)"
WORKFLOW = "unsigned-release.yml"
github_token = None


def output(*args, **kwargs):
    return subprocess.check_output(args, text=True, timeout=120, **kwargs).strip()


def git(*args):
    return output("git", "--no-replace-objects", *args)


def github_output(*args, **kwargs):
    require(github_token, "A temporary GitHub token is required")
    executable = shutil.which("gh")
    require(executable, "Missing GitHub CLI")
    # All commands address github.com explicitly. Exclude credential helpers,
    # pagers, Git, debug settings and the workstation's saved gh configuration.
    with tempfile.TemporaryDirectory() as home:
        env = {k: os.environ[k] for k in ("SSL_CERT_FILE", "SSL_CERT_DIR", "HTTPS_PROXY", "NO_PROXY")
               if k in os.environ}
        env.update(GH_TOKEN=github_token, HOME=home, GH_CONFIG_DIR=home, PATH="/nonexistent",
                   GH_PROMPT_DISABLED="1", GH_NO_UPDATE_NOTIFIER="1", LC_ALL="C")
        return output(executable, *args, env=env, **kwargs)


def gh(*args, **kwargs):
    return github_output(*args, "--repo", f"github.com/{REPO}", **kwargs)


def repo_api(path=""):
    return json.loads(github_output("api", "--hostname", "github.com", f"repos/{REPO}{path}"))


def refs(lines):
    return {ref: oid for oid, ref in (line.split() for line in lines.splitlines())}


def version(value):
    require(re.fullmatch(VERSION, value), f"Invalid release version {value!r}")
    return tuple(map(int, value.split(".")))


def code(value):
    require(re.fullmatch("[1-9][0-9]*", value) and int(value) <= 2100000000, "Invalid VERSION_CODE")
    return int(value)


def check_origin(ssh_only=False):
    allowed = [f"git@github.com:{REPO}", f"ssh://git@github.com/{REPO}"]
    if not ssh_only:
        allowed.append(URL)
    for options in ([], ["--push"]):
        urls = git("remote", "get-url", "--all", *options, "origin").splitlines()
        require(len(urls) == 1 and urls[0].removesuffix(".git") in allowed,
                "Expected the official origin for fetch and push (ship requires SSH)")


def remote_refs():
    return refs(git("ls-remote", "origin", "refs/heads/main", "refs/tags/v*"))


def history(remote, tag):
    highest = 0
    for ref, oid in remote.items():
        name = ref.removeprefix("refs/tags/v")
        if name == ref or not re.fullmatch(VERSION, name) or name == tag[1:]:
            continue
        require(version(name) < version(tag[1:]), f"Later release tag already exists: v{name}")
        require(git("show", f"{oid}:VERSION") == name, f"Inconsistent release tag v{name}")
        highest = max(highest, code(git("show", f"{oid}:VERSION_CODE")))
    return highest


def prepare(v, remote):
    tag = f"v{v}"
    ref = f"refs/tags/{tag}"
    require(ref not in remote and not git("tag", "--list", tag), f"{tag} already tagged")
    highest = history(remote, tag)
    base = git("show", "HEAD:VERSION")
    current = Path("VERSION").read_text().removesuffix("\n")
    require(version(v) >= version(base) and current in (base, v), "Unexpected version transition")
    base_code = code(git("show", "HEAD:VERSION_CODE"))
    next_code = max(highest + 1, base_code + (v != base))
    code(str(next_code))
    current_code = code(Path("VERSION_CODE").read_text().removesuffix("\n"))
    require(current_code in (base_code, next_code), "Unexpected uncommitted VERSION_CODE")
    for name, value in (("VERSION", v), ("VERSION_CODE", str(next_code))):
        path = Path(name)
        if path.read_text() != value + "\n":
            with tempfile.NamedTemporaryFile(mode="w", dir=".", delete=False) as tmp:
                tmp.write(value + "\n")
            os.chmod(tmp.name, 0o644)
            os.replace(tmp.name, path)
    print(f"Prepared {tag}, versionCode {next_code}")


def checked_source(v):
    require(not git("status", "--porcelain", "--untracked-files=all"), "Expected a clean checkout")
    info = signing["provenance"](git("rev-parse", "HEAD"))
    require(info["version"] == v, "VERSION differs from requested tag")
    # Require canonical metadata as read by Gradle.
    require(Path("VERSION").read_text().removesuffix("\n") == v and
            Path("VERSION_CODE").read_text().removesuffix("\n") == str(info["versionCode"]),
            "Inconsistent version metadata")
    info["signing_certificate_sha256"] = signing["enrolled_certificate"](Path("release"))
    return info


def checked_tag(tag, commit, remote, create=False):
    ref = f"refs/tags/{tag}"
    if not git("tag", "--list", tag):
        require(create and ref not in remote, f"Missing local tag or conflicting remote tag {tag}")
        git("tag", "--annotate", "--no-sign", "--message", f"PeerUnlock Android {tag}", tag, commit)
    oid = git("rev-parse", ref)
    headers = git("cat-file", "-p", oid).split("\n\n", 1)[0].splitlines()
    require(git("cat-file", "-t", oid) == "tag" and
            headers[:3] == [f"object {commit}", "type commit", f"tag {tag}"],
            f"{tag} must be an annotated tag for the reviewed commit")
    if create and ref not in remote:
        git("-c", "push.followTags=false", "push", "origin", f"{oid}:{ref}")
        remote = remote_refs()
    require(remote.get(ref) == oid and remote.get(ref + "^{}") == commit,
            f"Remote {tag} differs from the reviewed annotated tag")


def members(directory, names):
    entries = list(directory.iterdir())
    require({p.name for p in entries} == set(names) and
            all(p.is_file() and not p.is_symlink() for p in entries), f"Unexpected files in {directory}")


def sums(directory, names):
    return "".join(f"{digest(directory / name)}  {name}\n" for name in names)


def same(a, b):
    require(subprocess.run(["cmp", "--silent", a, b]).returncode == 0, f"Byte comparison failed: {a} and {b}")


def local_build(work, info):
    require(platform.system() == "Linux" and platform.machine() == "x86_64",
            "Independent release build requires the x86_64-linux workstation")
    apk = work / "local" / f"peerunlock-{info['version']}-unsigned.apk"
    receipt = work / "local.sha256"
    if receipt.exists():
        require(receipt.read_text() == digest(apk), "Local rebuild checkpoint mismatch")
        return apk
    flake = f"git+{Path.cwd().as_uri()}?rev={info['source_commit']}#unsigned-release"
    args = ["nix", "build", "--no-update-lock-file", "--builders", "", "--print-build-logs",
            "--out-link", work / "local", flake]
    # A pre-existing store output needs an explicit local rebuild as well.
    subprocess.run(args, check=True)
    subprocess.run([*args, "--rebuild"], check=True)
    tmp = work / "local.sha256.tmp"
    tmp.write_text(digest(apk))
    tmp.replace(receipt)
    return apk


def ci_run(info):
    commit, tag = info["source_commit"], "v" + info["version"]
    fields = "databaseId,url,headBranch,headSha,event,status,conclusion,attempt"
    deadline = time.monotonic() + 3600
    while time.monotonic() < deadline:
        runs = json.loads(gh("run", "list", "--workflow", WORKFLOW, "--commit", commit, "--event",
                             "push", "--limit", "100", "--json", fields))
        matches = [r for r in runs if (r["headSha"], r["headBranch"], r["event"]) == (commit, tag, "push")]
        require(len(matches) <= 1, f"Ambiguous workflow runs for {tag}")
        if matches:
            run = matches[0]
            require(type(run["databaseId"]) is int and run["databaseId"] > 0 and
                    type(run["attempt"]) is int and run["attempt"] > 0 and
                    run["url"] == f"{URL}/actions/runs/{run['databaseId']}", "Unexpected workflow identity")
            if run["status"] == "completed":
                require(run["conclusion"] == "success", f"CI {run['conclusion']}: {run['url']}")
                return run
        time.sleep(15)
    raise ValueError(f"Timed out waiting for {WORKFLOW} push for {tag} at {commit}")


def compare_ci(directory, local, info, run):
    v, commit = info["version"], info["source_commit"]
    name = f"peerunlock-{v}-unsigned.apk"
    members(directory, [name, "SHA256SUMS", "provenance.txt"])
    require((directory / "SHA256SUMS").read_bytes() == sums(directory, [name]).encode(),
            "CI APK checksum mismatch")
    expected = [f"repository={REPO}", f"commit={commit}", "event=push", f"ref=refs/tags/v{v}",
                f"version={v}", f"tag=v{v}", f"version_code={info['versionCode']}",
                "package=packages.x86_64-linux.unsigned-release",
                f"workflow_run={run['databaseId']}/{run['attempt']}"]
    for file in ("flake.lock", "package-deps.json"):
        expected.append(f"{digest(Path(file))}  {file}")
    require((directory / "provenance.txt").read_text().splitlines() == expected, "CI provenance mismatch")
    same(local, directory / name)


def evidence(work, info, download):
    local = local_build(work, info) if download else work / "local" / f"peerunlock-{info['version']}-unsigned.apk"
    checksum = digest(local)
    require((work / "local.sha256").read_text() == checksum, "Independent rebuild checkpoint mismatch")
    run = ci_run(info)
    ci = work / f"ci-{run['databaseId']}-{run['attempt']}"
    if download and not ci.exists():
        with tempfile.TemporaryDirectory(dir=work) as temp:
            bundle = Path(temp) / "bundle"
            gh("run", "download", str(run["databaseId"]), "--name", "qualified-unsigned", "--dir", bundle)
            compare_ci(bundle, local, info, run)
            bundle.rename(ci)
    else:
        compare_ci(ci, local, info, run)
    return local, dict(info, release_tag="v" + info["version"], ci_run_id=run["databaseId"],
                       ci_run_attempt=run["attempt"], ci_run_url=run["url"],
                       independently_reproduced_unsigned_sha256=checksum, unsigned_apk_sha256=checksum)


def names(info):
    stem = "peerunlock-android-" + info["release_tag"]
    return [stem + ".apk", stem + "-unsigned.apk", "build.json", "SHA256SUMS"]


def verify_assets(assets, local, info):
    signed, unsigned, manifest, checksums = names(info)
    members(assets, names(info))
    same(local, assets / unsigned)
    expected = dict(info, signed_apk_sha256=digest(assets / signed))
    require((assets / manifest).read_bytes() == (json.dumps(expected, indent=2) + "\n").encode(),
            "Invalid release metadata")
    require((assets / checksums).read_bytes() == sums(assets, [signed, unsigned, manifest]).encode(),
            "Invalid release checksums")
    subprocess.run(["bash", TOOLS / "verify-apk.sh", "release", assets / unsigned,
                    info["version"], str(info["versionCode"])], check=True)
    signer = Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0/apksigner"
    signing["verify_signed"](signer, assets / signed, info["signing_certificate_sha256"],
                             signing["inventory"](assets / unsigned, unsigned=True))


def release(work, local, info):
    assets = work / "assets"
    signed, unsigned, manifest, checksums = names(info)
    if assets.exists():
        verify_assets(assets, local, info)
        print(assets)
        return
    checkpoint = work / "signed"
    if not checkpoint.exists():
        key = Path(os.environ.get("PEERUNLOCK_KEYSTORE", ""))
        require(key.is_absolute() and not key.resolve().is_relative_to(Path.cwd()) and
                not key.resolve().is_relative_to("/nix/store"), "Set PEERUNLOCK_KEYSTORE to a private external path")
        with tempfile.TemporaryDirectory(dir=work) as temp:
            dest = Path(temp) / "signed"
            # No inherited GitHub environment, home, agents, or network interface.
            unshare = shutil.which("unshare")
            require(unshare, "Missing util-linux unshare for isolated signing")
            subprocess.run([unshare, "--user", "--map-current-user", "--net", "--",
                            os.environ["RELEASE_SIGNER"], "--unsigned", local,
                            "--unsigned-sha256", info["unsigned_apk_sha256"],
                            "--source-commit", info["source_commit"], "--keystore", key,
                            "--output-dir", dest], check=True,
                           env={"HOME": temp, "PATH": os.defpath, "LC_ALL": "C"})
            dest.rename(checkpoint)
    with tempfile.TemporaryDirectory(dir=work) as temp:
        ready = Path(temp) / "assets"
        ready.mkdir()
        shutil.copyfile(checkpoint / signed, ready / signed)
        shutil.copyfile(local, ready / unsigned)
        original = json.loads((checkpoint / manifest).read_text())
        require(original["source_commit"] == info["source_commit"] and
                original["unsigned_apk_sha256"] == info["unsigned_apk_sha256"] and
                original["signed_apk_sha256"] == digest(ready / signed),
                "Signed checkpoint does not match the reproduced APK")
        data = dict(info, signed_apk_sha256=original["signed_apk_sha256"])
        (ready / manifest).write_text(json.dumps(data, indent=2) + "\n")
        (ready / checksums).write_text(sums(ready, [signed, unsigned, manifest]))
        verify_assets(ready, local, info)
        ready.rename(assets)
    print(assets)


def release_view(tag):
    try:
        return json.loads(gh("release", "view", tag, "--json", "databaseId,tagName,isDraft,isImmutable,assets,url",
                             stderr=subprocess.PIPE))
    except subprocess.CalledProcessError as error:
        if error.stderr.strip() == "release not found":
            return None
        raise ValueError(f"Cannot inspect {tag}: {error.stderr.strip()}") from error


def uploaded(view, info, draft, release_id):
    require(view and view["tagName"] == info["release_tag"] and view["isDraft"] is draft and
            view["databaseId"] == release_id, "Unexpected release identity or publication state")
    if not draft:
        require(view.get("isImmutable") is True, "GitHub did not confirm the published release is immutable")
    items = view["assets"]
    files = {item["name"] for item in items}
    require(files <= set(names(info)) and len(files) == len(items) and
            all(item["state"].lower() == "uploaded" for item in items), "Unexpected release assets")
    return files


def check_download(tag, assets, files):
    if not files:
        return
    with tempfile.TemporaryDirectory() as temp:
        patterns = []
        for name in sorted(files):
            patterns.extend(["--pattern", name])
        gh("release", "download", tag, "--dir", temp, *patterns)
        directory = Path(temp)
        members(directory, files)
        for name in files:
            same(assets / name, directory / name)


def check_immutability():
    settings = repo_api("/immutable-releases")
    require(isinstance(settings, dict) and settings.get("enabled") is True,
            f"Cannot confirm immutable releases are enabled for {REPO}")


def publication_state(tag, resume):
    view = release_view(tag)
    if view:
        require(view["isDraft"], f"{tag} is already published")
        require(resume, f"Inspect the existing draft, then use publish with --resume-draft for {tag}")
    else:
        require(not resume, f"No draft exists for {tag}")
    return view


def publish(assets, info, resume):
    check_immutability()
    tag = info["release_tag"]
    view = publication_state(tag, resume)
    if not view:
        gh("release", "create", tag, "--draft", "--verify-tag", "--target", info["source_commit"],
           "--title", f"PeerUnlock Android {tag}", "--notes", f"Unsigned build: {info['ci_run_url']}")
        view = release_view(tag)
    require(view, "Cannot locate draft after creation")
    identity = view["databaseId"]
    files = uploaded(view, info, True, identity)
    check_download(tag, assets, files)
    expected = set(names(info))
    missing = sorted(expected - files)
    if missing:
        gh("release", "upload", tag, *[assets / name for name in missing])
    view = release_view(tag)
    require(uploaded(view, info, True, identity) == expected, "Incomplete draft upload")
    check_download(tag, assets, expected)
    current = release_view(tag)
    require(uploaded(current, info, True, identity) == expected and
            {a["id"] for a in current["assets"]} == {a["id"] for a in view["assets"]},
            "Draft changed during verification")
    checked_tag(tag, info["source_commit"], remote_refs())
    gh("release", "edit", tag, "--draft=false")
    final = release_view(tag)
    require(uploaded(final, info, False, identity) == expected, "Published assets differ")
    check_download(tag, assets, expected)
    print(final["url"])


def ship_prepare(v):
    require(git("branch", "--show-current") == "main", "Expected main")
    git("fetch", "--tags", "origin", "refs/heads/main")
    remote = remote_refs()
    base = remote["refs/heads/main"]
    if git("rev-parse", "HEAD") != base:
        # A push can fail just after ship commits the metadata.
        require(git("show", "-s", "--format=%P", "HEAD") == base and git("show", "HEAD:VERSION") == v
                and set(git("diff", "--name-only", base, "HEAD").splitlines()) <= {"VERSION", "VERSION_CODE"},
                "Synchronize main with origin/main before shipping")
    if git("tag", "--list", "v" + v):
        require(git("rev-parse", f"refs/tags/v{v}^{{commit}}") == git("rev-parse", "HEAD")
                and not git("status", "--porcelain", "--untracked-files=all"),
                "Resume from the clean tagged commit")
        return
    prepare(v, remote)


def main():
    global github_token
    github_token = os.environ.pop("GH_TOKEN", None)
    os.environ.pop("GITHUB_TOKEN", None)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["prepare-release", "release-preflight", "release-tag", "release", "publish"])
    parser.add_argument("version")
    parser.add_argument("--resume-draft", action="store_true")
    parser.add_argument("--ship", action="store_true", help=argparse.SUPPRESS)
    args = parser.parse_args()
    v = args.version
    version(v)
    require(not args.resume_draft or args.command == "publish", "--resume-draft requires publish")
    require(not args.ship or args.command == "prepare-release", "--ship requires prepare-release")
    if args.command in ("release-preflight", "release", "publish"):
        if github_token is None:
            require(sys.stdin.isatty(), "Use a terminal for the temporary GitHub token")
            warnings.simplefilter("error", getpass.GetPassWarning)
            github_token = getpass.getpass("Fine-grained GitHub token (hidden): ")
        require(github_token.startswith("github_pat_"), "Expected a fine-grained GitHub token")
    if args.command == "release-preflight":
        require(repo_api().get("full_name") == REPO, "Unexpected GitHub repository")
        require(repo_api(f"/actions/workflows/{WORKFLOW}").get("state") == "active", "Release workflow inactive")
        check_immutability()
        publication_state("v" + v, resume=False)
        return
    require(Path(git("rev-parse", "--show-toplevel")) == Path.cwd(), "Run from the checkout root")
    check_origin(ssh_only=args.ship)
    if args.ship:
        return ship_prepare(v)
    remote = remote_refs()
    if args.command == "prepare-release":
        return prepare(v, remote)
    info = checked_source(v)
    tag, commit = "v" + v, info["source_commit"]
    if args.command == "release-tag":
        require(git("branch", "--show-current") == "main" and remote.get("refs/heads/main") == commit,
                "Expected main synchronized with origin/main")
        require(info["versionCode"] > history(remote, tag), "versionCode must exceed prior releases")
        checked_tag(tag, commit, remote, create=True)
        print(f"{tag} at {commit}")
        return
    checked_tag(tag, commit, remote)
    state = Path(os.environ.get("XDG_STATE_HOME") or Path.home() / ".local/state").resolve()
    require(not state.is_relative_to(Path.cwd()), "Release state must be outside the checkout")
    work = state / "peerunlock-android" / tag / commit
    work.mkdir(mode=0o700, parents=True, exist_ok=True)
    with (work / "lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        local, info = evidence(work, info, args.command == "release")
        if args.command == "release":
            release(work, local, info)
            print(f"{REPO} {tag} (versionCode {info['versionCode']}) at {commit}\n"
                  f"CI {info['ci_run_url']} attempt {info['ci_run_attempt']}\n"
                  f"Reproduced unsigned APK SHA-256 {info['unsigned_apk_sha256']}", file=sys.stderr)
        else:
            assets = work / "assets"
            verify_assets(assets, local, info)
            publish(assets, info, args.resume_draft)


if __name__ == "__main__":
    os.umask(0o077)
    try:
        main()
    except (ValueError, OSError, KeyError, TypeError, subprocess.SubprocessError, BadZipFile) as error:
        sys.exit(str(error))
    finally:
        github_token = None
