"""Build only the isolated HuiXin test client. No release, publishing or live API calls."""
import argparse
import base64
import hashlib
import io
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
SDK_FILE = "HUIXIN_DIRECT_SDK"
SDK_HASH = "HUIXIN_DIRECT_SDK_SHA256"
SDK_API = "dev.codex.hfutcampus.HuiXinDirectSdk"
DESCRIPTOR = "META-INF/services/" + SDK_API
MAX_SDK = 64 * 1024 * 1024


def _entry(archive, name, limit):
    if archive.namelist().count(name) != 1 or archive.getinfo(name).file_size > limit:
        raise ValueError("Missing, oversized or duplicate payment SDK component.")
    return archive.read(name)


def _provider(archive):
    descriptor = _entry(archive, DESCRIPTOR, 2048).decode("ascii")
    names = [s.split("#", 1)[0].strip() for s in descriptor.splitlines()]
    names = [n for n in names if n]
    if len(names) != 1 or not re.fullmatch(r"(?:[A-Za-z_]\w*\.)+[A-Za-z_]\w*", names[0]):
        raise ValueError("Expected one approved payment SDK provider.")
    return names[0]


def configure_direct(env, directory, required=False):
    """Stage a digest-pinned, self-contained SDK. Never resolve classes from a URL at runtime."""
    for key in ("HFUT_HUIXIN_DIRECT_FILE", "HFUT_HUIXIN_DIRECT_HASH"):
        env.pop(key, None)
    path = env.pop(SDK_FILE, "")
    digest = env.pop(SDK_HASH, "").lower()
    if not required and not path and not digest:
        return None
    if env.get(SECRET) or env.get(URL):
        raise ValueError("A test gateway grant cannot be used as a direct payment credential.")
    if not path or not re.fullmatch("[a-f0-9]{64}", digest):
        raise ValueError("Direct mode needs the approved HUIXIN_DIRECT_SDK file and HUIXIN_DIRECT_SDK_SHA256.")
    source = Path(path)
    if source.suffix not in (".aar", ".jar") or not source.is_file() or source.stat().st_size > MAX_SDK:
        raise ValueError("Expected the approved local Android payment SDK (.aar or .jar).")
    blob = source.read_bytes()
    if hashlib.sha256(blob).hexdigest() != digest:
        raise ValueError("Direct payment SDK checksum mismatch.")
    classes = blob
    if source.suffix == ".aar":
        with zipfile.ZipFile(io.BytesIO(blob)) as aar:
            classes = _entry(aar, "classes.jar", MAX_SDK)
    with zipfile.ZipFile(io.BytesIO(classes)) as jar:
        provider = _provider(jar)
        implementation = _entry(jar, provider.replace(".", "/") + ".class", 4 * 1024 * 1024)
        if (not implementation.startswith(b"\xca\xfe\xba\xbe") or
                SDK_API.replace(".", "/") + ".class" in jar.namelist()):
            raise ValueError("Use a payment SDK implementation built against the compile-only API.")
    staged = directory / ("direct-sdk" + source.suffix)
    with staged.open("xb") as stream:
        stream.write(blob)
    env["HFUT_HUIXIN_DIRECT_FILE"] = str(staged.resolve())
    env["HFUT_HUIXIN_DIRECT_HASH"] = digest
    return provider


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


def check_archive(path, key, url, asset, version, provider=None):
    with zipfile.ZipFile(path) as apk:
        if provider is not None:
            if asset is not None or _provider(apk) != provider:
                raise ValueError("Unexpected direct payment SDK registration in APK.")
        elif DESCRIPTOR in apk.namelist():
            raise ValueError("Stale direct payment SDK registration in APK.")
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


def build(*, offline=False, require=False, direct=False):
    version = version_code()
    with tempfile.TemporaryDirectory(prefix="hfut-huixin-grant-") as tmp:
        env = os.environ.copy()
        provider = configure_direct(env, Path(tmp), direct)
        if require and provider:
            raise ValueError("Choose only one payment channel.")
        key, url, asset = configure(env, Path(tmp), version, require)
        mode = "direct SDK, enrollment checked on device" if provider else (
            "8-hour manual gateway access" if asset else "no payment gateway")
        print("HuiXin test mode: " + mode, flush=True)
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
        check_archive(APK, key, url, asset, version, provider)
        digest = hashlib.sha256(APK.read_bytes()).hexdigest()
        APK.with_suffix(".apk.sha256").write_text(digest + "  " + APK.name + "\n", encoding="ascii")
        print("Verified test APK SHA-256 " + digest)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--offline", action="store_true", help="Use only locally cached Gradle dependencies.")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--require-gateway", action="store_true", help="Require an 8-hour gateway grant.")
    mode.add_argument("--require-direct", action="store_true", help="Require a pinned direct SDK. Never fall back to a gateway or demo.")
    args = parser.parse_args()
    try:
        build(offline=args.offline, require=args.require_gateway, direct=args.require_direct)
    except (ValueError, OSError, zipfile.BadZipFile, subprocess.CalledProcessError) as error:
        # Never include environmental values, command output or provider responses in diagnostics.
        reason = str(error) if type(error) is ValueError else type(error).__name__
        sys.exit("HuiXin test package rejected: " + reason)
