"""Validate a distribution APK before signing and publishing it. Python 3.11+."""
import argparse
import base64
import hashlib
import os
from pathlib import Path
import re
import subprocess
import tempfile
from zipfile import ZipFile


TAG = re.compile(r"v(0|[1-9][0-9]{0,3})\.(0|[1-9][0-9]{0,2})\.(0|[1-9][0-9]{0,2})")
PACKAGE = "org.hirmos.android"
TOOLS = "37.0.0"


def require(ok, message):
    if not ok:
        raise ValueError(message)


def version(tag):
    match = TAG.fullmatch(tag)
    require(match, "Expected a stable tag vMAJOR.MINOR.PATCH")
    major, minor, patch = map(int, match.groups())
    code = major * 1_000_000 + minor * 1_000 + patch
    require(0 < code < 2_100_000_000, "Version outside supported range")
    return tag[1:], code


def check_order(tag, others):
    _, code = version(tag)
    for previous in others:
        if previous != tag and TAG.fullmatch(previous):
            require(code > version(previous)[1], f"Version must be higher than {previous}")


def run(*args, env=None):
    return subprocess.check_output(args, text=True, env=env)


def tool(name):
    return Path(os.environ["ANDROID_HOME"]) / "build-tools" / TOOLS / name


def inspect(apk, tag):
    name, code = version(tag)
    info = run(tool("aapt2"), "dump", "badging", apk)
    expected = f"package: name='{PACKAGE}' versionCode='{code}' versionName='{name}'"
    require(info.startswith(expected), "Wrong package, version or versionCode")
    require("application-label:'Hirmos'" in info.splitlines(), "Wrong app label")
    require("application-debuggable" not in info, "Refusing a debuggable APK")
    require(re.search(r"^(?:minSdkVersion|sdkVersion):'29'$", info, re.M), "Unexpected minimum SDK")
    manifest = run(tool("aapt2"), "dump", "xmltree", apk, "--file", "AndroidManifest.xml")
    require(re.search(r":usesCleartextTraffic\(\w+\)=false", manifest), "Cleartext traffic must be disabled")
    # R8 may shorten the XML path. Look up the actual resource referenced by the manifest.
    network = re.search(r":networkSecurityConfig\(\w+\)=@(0x[0-9a-f]+)", manifest)
    require(network, "Missing network policy")
    resources = run(tool("aapt2"), "dump", "resources", apk)
    policy = re.search(r"resource " + network[1] + r" xml/\S+\s+\(\) \(file\) (\S+)", resources)
    require(policy, "Cannot resolve network policy")
    xml = run(tool("aapt2"), "dump", "xmltree", apk, "--file", policy[1])
    require("cleartextTrafficPermitted=false" in xml and "cleartextTrafficPermitted=true" not in xml,
            "Refusing a lab network configuration")
    with ZipFile(apk) as archive:
        require(not any(Path(x).name in {"signal_a.wav", "signal_b.wav", "online-contract.json"}
                        for x in archive.namelist()), "Found test assets")
    run(tool("zipalign"), "-c", "-P", "16", "4", apk)
    print(f"Hirmos {name} ({code}), {PACKAGE}, alignment OK")


def verify_certificate(info, expected):
    digest = expected.strip().replace(":", "").lower()
    require(re.fullmatch("[0-9a-f]{64}", digest), "Expected the certificate SHA-256 fingerprint")
    # Build Tools 37 emit "V3.0 Signer:" instead of the older "Signer #1".
    require("Number of signers: 1" in info.splitlines(), "Expected exactly one signer")
    signers = re.findall(r"^(?:V[0-9.]+ Signer:|Signer #\d+) certificate SHA-256 digest: ([0-9a-fA-F]+)$",
                         info, re.M)
    require([s.lower() for s in signers] == [digest], "Unexpected signing certificate")
    require("CN=Android Debug" not in info, "Refusing a debug certificate")


def sign(apk, tag, destination):
    # The key only exists in the signing job, after compilation and validation.
    values = {key: os.environ.pop(key, "") for key in (
        "ANDROID_KEYSTORE_BASE64", "ANDROID_KEY_ALIAS", "ANDROID_STORE_PASSWORD",
        "ANDROID_KEY_PASSWORD", "ANDROID_CERT_SHA256")}
    for key, value in values.items():
        require(value.strip(), f"Missing {key} in android-release")
    inspect(apk, tag)
    destination.mkdir(parents=True, exist_ok=True)
    target = destination / f"hirmos-{tag}.apk"
    checksum = target.with_suffix(".apk.sha256")
    require(not target.exists() and not checksum.exists(), "Refusing to overwrite release files")
    signer = tool("apksigner")
    with tempfile.TemporaryDirectory(dir=destination) as folder:
        signed = Path(folder) / target.name
        with tempfile.TemporaryDirectory() as private:
            keyfile = Path(private) / "signing.keystore"
            keyfile.write_bytes(base64.b64decode(values["ANDROID_KEYSTORE_BASE64"].strip(), validate=True))
            run(signer, "sign", "--ks", keyfile, "--ks-key-alias", values["ANDROID_KEY_ALIAS"],
                "--ks-pass", "env:ANDROID_STORE_PASSWORD", "--key-pass", "env:ANDROID_KEY_PASSWORD",
                "--v4-signing-enabled", "false", "--out", signed, apk,
                env={**os.environ, **{k: v for k, v in values.items() if k.endswith("_PASSWORD")}})
        info = run(signer, "verify", "--verbose", "--print-certs", signed)
        verify_certificate(info, values["ANDROID_CERT_SHA256"])
        inspect(signed, tag)
        with signed.open("rb") as stream:
            digest = hashlib.file_digest(stream, "sha256").hexdigest()
        signed.rename(target)
        checksum.write_text(f"{digest}  {target.name}\n", encoding="ascii")
    print(f"Verified {target.name} and {checksum.name}")


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("action", choices=["tag", "inspect", "sign"])
    cli.add_argument("tag")
    cli.add_argument("apk", nargs="?", type=Path)
    cli.add_argument("--output", default=Path("dist"), type=Path)
    args = cli.parse_args()
    version(args.tag)
    if args.action == "tag":
        run("git", "merge-base", "--is-ancestor", "HEAD", "origin/main")
        require(run("git", "rev-parse", "HEAD") == run("git", "rev-list", "-1", "refs/tags/" + args.tag),
                "Tag and checkout differ")
        check_order(args.tag, run("git", "tag", "--merged", "origin/main", "--list", "v*").splitlines())
    elif not args.apk:
        cli.error("APK path required")
    elif args.action == "inspect":
        inspect(args.apk, args.tag)
    else:
        sign(args.apk, args.tag, args.output)


if __name__ == "__main__":
    try:
        main()
    except subprocess.CalledProcessError as error:
        raise SystemExit(f"{Path(error.cmd[0]).name} failed ({error.returncode})") from None
    except (ValueError, OSError) as error:
        raise SystemExit(str(error)) from None
