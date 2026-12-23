"""Build only the isolated HuiXin test client. No release, publishing or live API calls."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import zipfile

from huixin_grant import APP, ASSET, issue, verify

ROOT = Path(__file__).resolve().parents[1]
APK = ROOT / "app/build/outputs/apk/huixinTest/app-huixinTest.apk"
SECRET = "HUIXIN_PAYMENT_KEY"
URL = "HUIXIN_PAYMENT_URL"
GRANT = "HFUT_HUIXIN_GRANT_DIR"


def version_code():
    version = (ROOT / "version.properties").read_text(encoding="utf-8")
    code = re.findall(r"^versionCode=([1-9][0-9]*)$", version, re.M)
    if len(code) != 1:
        raise ValueError("Invalid version.properties.")
    return int(code[0])


def configure(env, directory, version, require=False):
    """Consume the CI secret in this process only, never pass it as a Gradle argument/input."""
    key = env.pop(SECRET, "")
    url = env.pop(URL, "")
    env.pop(GRANT, None)
    if not key and not url and not require:
        return "", "", None
    if not key or not url:
        raise ValueError("Set HUIXIN_PAYMENT_KEY and HUIXIN_PAYMENT_URL together for the managed test gateway.")
    token = issue(key, url, version)
    verify(token, key, url, version)
    asset = json.dumps({"grant": token}, separators=(",", ":")).encode("ascii")
    path = directory / ASSET
    with path.open("xb") as stream:
        stream.write(asset)
    env[GRANT] = str(directory)
    return key, url, asset


def check_archive(path, key, url, asset, version):
    with zipfile.ZipFile(path) as apk:
        entry = "assets/" + ASSET
        if apk.namelist().count(entry) != int(asset is not None):
            raise ValueError("Missing, stale or duplicate test grant in APK.")
        if asset is None:
            return
        if apk.read(entry) != asset:
            raise ValueError("Unexpected test grant in APK.")
        verify(json.loads(asset)["grant"], key, url, version)
        raw = key.encode("ascii")
        variants = (raw, key.encode("utf-16le"), base64.b64encode(raw), base64.urlsafe_b64encode(raw))
        for item in apk.infolist():
            data = apk.read(item)
            if any(marker in data for marker in variants):
                raise ValueError("Refusing artifact containing the build secret.")


def build(*, offline=False, require=False):
    version = version_code()
    with tempfile.TemporaryDirectory(prefix="hfut-huixin-grant-") as tmp:
        env = os.environ.copy()
        key, url, asset = configure(env, Path(tmp), version, require)
        print("HuiXin test mode: " + ("8-hour manual gateway access" if asset else "no payment gateway"), flush=True)
        # Do not reuse a daemon/build cache containing an expired test grant.
        wrapper = "gradlew.bat" if os.name == "nt" else "gradlew"
        cmd = [str(ROOT / wrapper), "--no-daemon", "--no-build-cache", "--no-configuration-cache", "--console=plain"]
        if offline:
            cmd.append("--offline")
        subprocess.run(cmd + [":app:assembleHuixinTest"], cwd=ROOT, env=env, check=True)
        metadata = json.loads(APK.with_name("output-metadata.json").read_text(encoding="utf-8"))
        elements = metadata.get("elements", [])
        if (metadata.get("applicationId") != APP or len(elements) != 1 or
                elements[0].get("versionCode") != version or elements[0].get("outputFile") != APK.name):
            raise ValueError("Unexpected test APK identity.")
        check_archive(APK, key, url, asset, version)
        digest = hashlib.sha256(APK.read_bytes()).hexdigest()
        APK.with_suffix(".apk.sha256").write_text(digest + "  " + APK.name + "\n", encoding="ascii")
        print("Verified test APK SHA-256 " + digest)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--offline", action="store_true", help="Use only locally cached Gradle dependencies.")
    parser.add_argument("--require-gateway", action="store_true", help="Fail instead of building with payments disabled.")
    args = parser.parse_args()
    try:
        build(offline=args.offline, require=args.require_gateway)
    except (ValueError, OSError, zipfile.BadZipFile, subprocess.CalledProcessError) as error:
        # Never include environmental values, command output or provider responses in diagnostics.
        reason = str(error) if type(error) is ValueError else type(error).__name__
        sys.exit("HuiXin test package rejected: " + reason)
