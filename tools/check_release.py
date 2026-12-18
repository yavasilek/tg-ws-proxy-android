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
aapt = args.build_tools / ("aapt.exe" if os.name == "nt" else "aapt")
require(re.fullmatch(r"\d+\.\d+\.\d+", args.version), "Expected a numeric release version")
version = tuple(map(int, args.version.split(".")))
if version >= (1, 3, 15):
    require(args.code >= 145, "Rotated builds require versionCode >= 145")
    policy = "rotated"
elif version == (1, 3, 14):
    require(args.code == 144, "Bridge build requires versionCode 144")
    policy = "bridge"
else:
    require(args.code < 144, "Unexpected legacy versionCode")
    policy = "legacy"
java = Path(os.environ["JAVA_HOME"]) / "bin/java" if os.getenv("JAVA_HOME") else "java"
subprocess.run([java, "-cp", args.build_tools / "lib/apksigner.jar",
                Path(__file__).with_name("VerifySigners.java"), args.apk, policy], check=True)
badging = subprocess.check_output([aapt, "dump", "badging", args.apk], encoding="utf-8")
require(badging.startswith(f"package: name='com.yavasilek.tgwsproxy' versionCode='{args.code}' "
                           f"versionName='{args.version}' "), "Unexpected package or version")
require("application-debuggable" not in badging, "Debuggable APK")
require("sdkVersion:'21'" in badging.splitlines(), "Unexpected universal minSdk")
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
