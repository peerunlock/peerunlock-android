"""Local release signing. The flake supplies the verifier and public enrollment."""
import argparse
import base64
from datetime import datetime, timezone
from email.utils import parsedate_to_datetime
import getpass
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import warnings
from zipfile import BadZipFile, ZipFile


def require(condition, message):
    if not condition:
        raise ValueError(message)


def output(*args):
    return subprocess.check_output(args, text=True)


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def provenance(commit):
    require(re.fullmatch("[0-9a-f]{40}", commit), "Expected full qualified source commit")
    require(output("git", "--no-replace-objects", "cat-file", "-t", commit).strip() == "commit", "Expected commit")

    def source(name):
        return output("git", "--no-replace-objects", "show", f"{commit}:{name}")

    version = source("VERSION").strip()
    code = source("VERSION_CODE").strip()
    require(re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version), "Invalid VERSION")
    require(re.fullmatch("[1-9][0-9]*", code) and int(code) <= 2100000000, "Invalid VERSION_CODE")
    (mobile,) = re.findall(r'mobileArchive\("org\.peerunlock:peerunlock-mobile:([\w.-]+)@tar\.gz"\)',
                           source("build.gradle.kts"))
    archive = f"peerunlock/peerunlock/releases/download/v{mobile}/peerunlock-mobile-v{mobile}-android"
    sri = json.loads(source("package-deps.json"))["https://github.com"][archive]["tar.gz"]
    algorithm, encoded = sri.split("-", 1)
    raw = base64.b64decode(encoded, validate=True)
    require(algorithm == "sha256" and len(raw) == 32, "Invalid mobile archive digest")
    return dict(version=version, versionCode=int(code), source_commit=commit,
                mobile_library_version=mobile, mobile_archive_sha256=raw.hex())


def enrolled_certificate(directory):
    cert = directory / "certificate.der"
    pin = (directory / "certificate.sha256").read_text().strip()
    require(digest(cert) == pin, "Public certificate and fingerprint disagree")
    details = output("openssl", "x509", "-inform", "DER", "-in", cert, "-noout", "-text", "-dates")
    subject = output("openssl", "x509", "-inform", "DER", "-in", cert,
                     "-noout", "-subject", "-nameopt", "RFC2253").casefold()
    require("cn=android debug" not in subject and "cn=peerunlock android development" not in subject,
            "Development certificate cannot be enrolled for release")
    for field in ("Signature Algorithm: sha256WithRSAEncryption", "Public Key Algorithm: rsaEncryption",
                  "Public-Key: (4096 bit)"):
        require(field in details, f"Certificate requires {field}")
    dates = [parsedate_to_datetime(re.search(rf"^{field}=(.+)$", details, re.M)[1])
             for field in ("notBefore", "notAfter")]
    require(dates[0] <= datetime.now(timezone.utc) <= dates[1] and
            (dates[1] - dates[0]).days >= 25 * 365, "Invalid release certificate validity")
    return pin


def inventory(path, unsigned=False):
    with ZipFile(path) as apk:
        members = {}
        for entry in apk.infolist():
            name = entry.orig_filename
            require(name == entry.filename and name not in members, f"Ambiguous ZIP member {name!r}")
            if unsigned:
                require(not re.fullmatch(r"META-INF/(MANIFEST\.MF|[^/]+\.(SF|RSA|DSA|EC)|SIG-[^/]*)",
                                         name, re.I), "Input contains JAR signing metadata")
            with apk.open(entry) as stream:
                members[name] = (entry.compress_type, hashlib.file_digest(stream, "sha256").digest())
        if unsigned:
            with path.open("rb") as stream:
                stream.seek(apk.start_dir - 16)
                require(stream.read(16) != b"APK Sig Block 42", "Input contains APK signing block")
        return members


def verify_signed(signer, signed, pin, payload):
    for scheme, sdk in (("v2", ["--min-sdk-version", "24", "--max-sdk-version", "27"]), ("v3", [])):
        report = output(signer, "verify", "--verbose", "--print-certs", *sdk, signed).splitlines()
        require(any(line.startswith(f"Verified using {scheme} scheme (") and line.endswith(": true")
                    for line in report), f"Missing {scheme} signature")
        require("Number of signers: 1" in report and
                f"Signer #1 certificate SHA-256 digest: {pin}" in report, "Unexpected signing certificate")
    require(inventory(signed) == payload, "Signed APK payload differs from the qualified input")


def sign(signer, key, snapshot, signed, work):
    require(sys.stdin.isatty(), "Signing requires an interactive terminal")
    # Disable JDK keystore format fallback (in particular, JKS masquerading as PKCS#12).
    policy = work / "java.security"
    policy.write_text("keystore.type.compat=false\n")
    warnings.simplefilter("error", getpass.GetPassWarning)
    password = getpass.getpass("PeerUnlock release PKCS#12 password: ")
    require(password and not any(c in password for c in "\r\n\x00"), "Invalid password input")
    subprocess.run([Path(os.environ["JAVA_HOME"]) / "bin/java", "-Xmx1024M",
                    f"-Djava.security.properties={policy.as_uri()}", "-Dfile.encoding=UTF-8",
                    "-jar", signer.parent / "lib/apksigner.jar", "sign",
                    "--ks", key, "--ks-type", "PKCS12", "--ks-key-alias", "peerunlock-release",
                    "--ks-pass", "stdin", "--key-pass", "stdin", "--debuggable-apk-permitted", "false",
                    "--v1-signing-enabled", "false", "--v2-signing-enabled", "true",
                    "--v3-signing-enabled", "true", "--v4-signing-enabled", "false",
                    "--alignment-preserved", "true", "--out", signed, "--in", snapshot],
                   input=(password + "\n").encode() * 2, check=True,
                   env={k: os.environ[k] for k in ("PATH", "JAVA_HOME", "LC_ALL")})


def release(args, verifier, enrollment):
    info = provenance(args.source_commit)
    pin = enrolled_certificate(enrollment)
    destination = args.output_dir.absolute()
    require(not os.path.lexists(destination), "Output directory already exists")
    signer = Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0/apksigner"
    name = f"peerunlock-android-v{info['version']}.apk"
    with tempfile.TemporaryDirectory(dir=destination.parent, prefix=".peerunlock-") as temp:
        work = Path(temp)
        snapshot = work / "unsigned.apk"
        signed = work / name
        shutil.copyfile(args.unsigned, snapshot)
        require(digest(snapshot) == args.unsigned_sha256, "Qualified unsigned SHA-256 mismatch")
        subprocess.run(["bash", verifier, "release", snapshot, info["version"], str(info["versionCode"])],
                       check=True)
        payload = inventory(snapshot, unsigned=True)
        sign(signer, args.keystore, snapshot, signed, work)
        verify_signed(signer, signed, pin, payload)
        require(digest(args.unsigned) == args.unsigned_sha256, "Original unsigned APK changed")
        info.update(unsigned_apk_sha256=args.unsigned_sha256, signed_apk_sha256=digest(signed),
                    signing_certificate_sha256=pin)
        manifest = work / "build.json"
        manifest.write_text(json.dumps(info, indent=2) + "\n")
        sums = work / "SHA256SUMS"
        sums.write_text(f"{info['signed_apk_sha256']}  {name}\n{digest(manifest)}  build.json\n")
        destination.mkdir(mode=0o700)
        published = []
        try:
            for asset in (signed, manifest, sums):
                target = destination / asset.name
                os.link(asset, target)
                published.append(target)
        except BaseException:
            for target in published:
                target.unlink()
            destination.rmdir()
            raise


if __name__ == "__main__":
    os.umask(0o077)
    os.environ["LC_ALL"] = "C"
    os.environ["GIT_NO_LAZY_FETCH"] = "1"
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--unsigned", type=Path, required=True)
    parser.add_argument("--keystore", type=Path, required=True)
    parser.add_argument("--output-dir", type=Path, required=True)
    parser.add_argument("--source-commit", required=True)
    parser.add_argument("--unsigned-sha256", required=True)
    try:
        release(parser.parse_args(sys.argv[3:]), Path(sys.argv[1]), Path(sys.argv[2]))
    except (ValueError, OSError, KeyError, subprocess.CalledProcessError, BadZipFile, EOFError) as error:
        sys.exit(str(error))
