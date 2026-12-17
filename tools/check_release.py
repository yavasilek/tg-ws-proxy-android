"""Check a signed universal APK against the expected release before publishing."""
import argparse
import hashlib
import os
from pathlib import Path
import re
import subprocess
import tempfile
import zipfile


def require(condition, message):
    if not condition:
        raise SystemExit(message)


parser = argparse.ArgumentParser()
parser.add_argument("apk", type=Path)
parser.add_argument("build_tools", type=Path)
parser.add_argument("revision")
parser.add_argument("version")
parser.add_argument("code", type=int)
parser.add_argument("--strip", type=Path, help="NDK llvm-strip used by AGP")
args = parser.parse_args()
signer = args.build_tools / ("apksigner.bat" if os.name == "nt" else "apksigner")
aapt = args.build_tools / ("aapt.exe" if os.name == "nt" else "aapt")
cert = subprocess.check_output([signer, "verify", "--print-certs", args.apk], text=True)
require(re.findall(r"Signer #\d+ certificate SHA-256 digest: ([0-9a-f]+)", cert) ==
        ["34ac36062329ad1c6719aac3e5130d499b2891769fa44ad9376782ba83470c24"],
        "Unexpected update signer")
badging = subprocess.check_output([aapt, "dump", "badging", args.apk], encoding="utf-8")
require(badging.startswith(f"package: name='com.yavasilek.tgwsproxy' versionCode='{args.code}' "
                           f"versionName='{args.version}' "), "Unexpected package or version")
require("application-debuggable" not in badging, "Debuggable APK")
with zipfile.ZipFile(args.apk) as apk:
    require(apk.testzip() is None and len(set(apk.namelist())) == len(apk.namelist()),
            "Corrupt or duplicate archive entries")
    metadata = apk.read("META-INF/version-control-info.textproto").decode()
    require(re.findall(r'revision: "([^"]+)"', metadata) == [args.revision], "Unexpected Git revision")
    for arch in ("arm64-v8a", "armeabi-v7a"):
        name = f"lib/{arch}/libtgwsproxy.so"
        if args.strip:
            # AGP strips the Cargo output again, which can change ELF padding.
            target = {"arm64-v8a": "aarch64-linux-android", "armeabi-v7a": "armv7-linux-androideabi"}[arch]
            source = Path("target") / target / "release/libtgwsproxy.so"
            with tempfile.TemporaryDirectory() as tmp:
                stripped = Path(tmp) / "libtgwsproxy.so"
                subprocess.run([args.strip, "--strip-unneeded", "-o", stripped, source], check=True)
                require(apk.read(name) == stripped.read_bytes(), f"Native library mismatch: {arch}")
        else:
            require(apk.getinfo(name).file_size > 0, f"Missing library: {arch}")
print(hashlib.sha256(args.apk.read_bytes()).hexdigest(), args.apk.name)
