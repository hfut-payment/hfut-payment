"""Build the personal HuiXin client with one operator-issued payment key."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[1]
APK = ROOT / "app/build/outputs/apk/huixinTest/app-huixinTest.apk"
APP = "dev.codex.hfutcampus.huixintest"
SECRET = "HUIXIN_PAYMENT_KEY"
AUTH_ASSET = "huixin-direct-authorization.json"
DESCRIPTOR = "META-INF/services/dev.codex.hfutcampus.HuiXinDirectSdk"
RETIRED = ("HUIXIN_APPROVAL_KEY", "HUIXIN_APPROVAL_PROFILE", "HFUT_HUIXIN_APPROVAL_DIR")
RETIRED_ASSET = "assets/huixin-approval.json"
OLD_INPUTS = ("HUIXIN_PAYMENT_URL", "HUIXIN_DIRECT_SDK", "HUIXIN_DIRECT_SDK_URL",
              "HUIXIN_DIRECT_SDK_SHA256", "HUIXIN_DIRECT_AUTH_ID", "HFUT_HUIXIN_GRANT_DIR",
              "HFUT_HUIXIN_DIRECT_FILE", "HFUT_HUIXIN_DIRECT_HASH", "HFUT_HUIXIN_AUTH_DIR", *RETIRED)


def validate_key(env):
    key = env.get(SECRET, "")
    if not key or len(key) > 1024 or key != key.strip() or any(ord(c) < 32 or ord(c) == 127 for c in key):
        raise ValueError("Set HUIXIN_PAYMENT_KEY to the operator-issued payment key.")
    return key


def version_code():
    text = (ROOT / "version.properties").read_text(encoding="utf-8")
    codes = re.findall(r"^versionCode=([1-9][0-9]*)$", text, re.M)
    if len(codes) != 1:
        raise ValueError("Invalid version.properties.")
    return int(codes[0])


def check_archive(path):
    with zipfile.ZipFile(path) as apk:
        names = apk.namelist()
        forbidden = {DESCRIPTOR, RETIRED_ASSET, "assets/" + AUTH_ASSET, "assets/huixin-test-grant.json"}
        if forbidden.intersection(names) or names.count("classes.dex") != 1:
            raise ValueError("Unexpected SDK registration, gateway grant, or APK layout.")
        if len(names) != len(set(names)):
            raise ValueError("Duplicate APK entries.")


def build(offline=False):
    env = os.environ.copy()
    validate_key(env)
    for name in (*OLD_INPUTS, "HUIXIN_TEST_APK_P12_B64", "HUIXIN_TEST_APK_PASSWORD",
                 "HUIXIN_TEST_APK_CERT_SHA256"):
        env.pop(name, None)
    wrapper = ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")
    command = [str(wrapper), "--no-daemon", "--no-build-cache", "--no-configuration-cache", "--console=plain"]
    if offline:
        command.append("--offline")
    print("Building native HuiXin checkout with the configured payment credential.", flush=True)
    subprocess.run(command + [":app:assembleHuixinTest"], cwd=ROOT, env=env, check=True)
    metadata = json.loads(APK.with_name("output-metadata.json").read_text(encoding="utf-8"))
    elements = metadata.get("elements", [])
    if (metadata.get("applicationId") != APP or len(elements) != 1 or
            elements[0].get("versionCode") != version_code() or elements[0].get("outputFile") != APK.name):
        raise ValueError("Unexpected test APK identity.")
    check_archive(APK)
    digest = hashlib.sha256(APK.read_bytes()).hexdigest()
    APK.with_suffix(".apk.sha256").write_text(digest + "  " + APK.name + "\n", encoding="ascii")
    print("Verified test APK SHA-256 " + digest)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("--require-direct", action="store_true", help="Native direct checkout is the default.")
    args = parser.parse_args()
    try:
        build(args.offline)
    except (ValueError, OSError, zipfile.BadZipFile, subprocess.SubprocessError) as error:
        reason = str(error) if type(error) is ValueError else type(error).__name__
        sys.exit("HuiXin build failed: " + reason)
