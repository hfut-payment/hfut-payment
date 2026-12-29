"""Optionally sign a verified direct test APK with its own enrolled Android test certificate."""
import base64
import hashlib
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import zipfile

from build_huixin_test import APK, AUTH_ASSET, DESCRIPTOR, ROOT, version_code
from huixin_grant import APP, ASSET
from huixin_approval import ASSET as PROFILE_ASSET, KEY as SERVER_KEY

STORE = "HUIXIN_TEST_APK_P12_B64"
PASSWORD = "HUIXIN_TEST_APK_PASSWORD"
CERT = "HUIXIN_TEST_APK_CERT_SHA256"


def signing_input(env):
    raw, password, expected = (env.pop(name, "") for name in (STORE, PASSWORD, CERT))
    if not (raw or password or expected):
        return None
    expected = expected.lower()
    if not (raw and password and re.fullmatch("[a-f0-9]{64}", expected)):
        raise ValueError("Set both test APK signing secrets and its certificate SHA-256 together.")
    release = (ROOT / "scripts/release-certificate.sha256").read_text(encoding="ascii").strip().lower()
    if not re.fullmatch("[a-f0-9]{64}", release) or expected == release:
        raise ValueError("A distinct Android test signing certificate is required.")
    try:
        store = base64.b64decode("".join(raw.splitlines()), validate=True)
    except ValueError:
        raise ValueError("Invalid test Android PKCS#12 encoding.") from None
    if not store or len(store) > 65536:
        raise ValueError("Invalid test Android PKCS#12 size.")
    return store, password, expected


def _run(args, password=None):
    env = os.environ.copy()
    for name in (STORE, PASSWORD, CERT, SERVER_KEY):
        env.pop(name, None)
    if password is not None:
        env[PASSWORD] = password
    return subprocess.run(args, stdin=subprocess.DEVNULL, capture_output=True, check=True, env=env, timeout=90).stdout


def _direct_entries(path):
    with zipfile.ZipFile(path) as apk:
        files = apk.namelist()
        managed = "assets/" + PROFILE_ASSET
        if (files.count(DESCRIPTOR) + files.count(managed) != 1 or "assets/" + ASSET in files or
                managed in files and "assets/" + AUTH_ASSET in files):
            raise ValueError("Expected a verified direct test build.")
        return {name: apk.read(name) for name in (DESCRIPTOR, "assets/" + AUTH_ASSET, managed) if name in files}


def _checksum(path):
    return hashlib.sha256(path.read_bytes()).hexdigest() + "  " + APK.name + "\n"


def sign(config, apk=APK):
    store, password, expected = config
    tools = Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0"
    jdk = Path(os.environ["JAVA_HOME"]) / "bin"
    signer = [jdk / "java", "-jar", tools / "lib/apksigner.jar"]
    sha = apk.with_suffix(".apk.sha256")
    if sha.read_text(encoding="ascii") != _checksum(apk):
        raise ValueError("The input APK differs from the verified build.")
    _run(signer + ["verify", apk])
    identity = _run([tools / "aapt", "dump", "badging", apk])
    if not identity.startswith(f"package: name='{APP}' versionCode='{version_code()}' ".encode()):
        raise ValueError("Only the current isolated test package may be signed.")
    entries = _direct_entries(apk)
    with tempfile.TemporaryDirectory(prefix="huixin-sign-") as secret_dir, \
            tempfile.TemporaryDirectory(dir=apk.parent) as output_dir:
        key = Path(secret_dir) / "test.p12"
        with key.open("xb") as stream:
            stream.write(store)
        # Check the public identity before signing. Only one test identity is accepted.
        info = _run([jdk / "keytool", "-list", "-rfc", "-storetype", "PKCS12", "-keystore", key,
                     "-storepass:env", PASSWORD], password)
        certs = re.findall(rb"-----BEGIN CERTIFICATE-----(.*?)-----END CERTIFICATE-----", info, re.S)
        if len(certs) != 1 or hashlib.sha256(base64.b64decode(certs[0])).hexdigest() != expected:
            raise ValueError("The test signing certificate does not match the configured fingerprint.")
        signed = Path(output_dir) / apk.name
        _run(signer + ["sign", "--ks", key, "--ks-type", "PKCS12", "--ks-pass", "env:" + PASSWORD,
                       "--key-pass", "env:" + PASSWORD, "--v4-signing-enabled", "false", "--out", signed, apk],
             password)
        result = _run(signer + ["verify", "--print-certs", signed])
        fingerprints = re.findall(rb"Signer #\d+ certificate SHA-256 digest: ([a-f0-9]{64})", result)
        if fingerprints != [expected.encode()] or entries != _direct_entries(signed):
            raise ValueError("Signed test APK identity or registration mismatch.")
        digest = _checksum(signed)
        signed.replace(apk)
        sha.write_text(digest, encoding="ascii")
        print("Verified signed test APK SHA-256 " + digest.split()[0])


if __name__ == "__main__":
    try:
        config = signing_input(os.environ)
        if config is None:
            print("Using the default Android test certificate.")
        else:
            sign(config)
    except (ValueError, KeyError, OSError, zipfile.BadZipFile, subprocess.SubprocessError) as error:
        reason = str(error) if type(error) is ValueError else type(error).__name__
        sys.exit("Test APK signing failed: " + reason)
