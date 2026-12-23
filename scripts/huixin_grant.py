"""Build authorizations for the payfor test gateway. Never a campus payment signature.

The gateway can import verify() unchanged. It still authenticates the user, authorizes the
transaction and obtains the authoritative settlement through its own provider integration.
"""
import base64
import hashlib
import hmac
import json
import re
import secrets
import time
from urllib.parse import urlsplit

APP = "dev.codex.hfutcampus.huixintest"
ASSET = "huixin-test-grant.json"
SCOPE = "hfut.huixin.manual-test.v1"
LIFETIME = 8 * 60 * 60
MAX_SIZE = 4096
_BAD = "Invalid or expired HuiXin test grant."
_ALPHABET = re.compile(r"[a-zA-Z0-9_-]+")
_LABEL = r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"


def endpoint(value):
    """Exact HTTPS URL only. Don't let query strings, credentials or alternate ports enter the APK."""
    if not isinstance(value, str) or not 10 <= len(value) <= 512 or not value.isascii():
        raise ValueError("HUIXIN_PAYMENT_URL must be a dedicated HTTPS gateway URL.")
    # Conservative grammar shared with the mobile client.
    if not re.fullmatch(r"https://(?:" + _LABEL + r"\.)+[a-z]{2,63}(?:/[A-Za-z0-9_-]+)+", value):
        raise ValueError("HUIXIN_PAYMENT_URL must have a lowercase DNS name and an explicit path.")
    host = urlsplit(value).hostname
    if len(host) > 253 or host.endswith((".localhost", ".local", ".internal")):
        raise ValueError("Invalid HuiXin gateway hostname.")
    return value


def _key(value):
    if not isinstance(value, str) or not re.fullmatch(r"[!-~]{32,512}", value):
        raise ValueError("HUIXIN_PAYMENT_KEY must be a high-entropy gateway secret (32–512 printable ASCII characters).")
    return value.encode("ascii")


def _encode(value):
    return base64.urlsafe_b64encode(value).rstrip(b"=").decode("ascii")


def _tag(key, payload):
    return _encode(hmac.new(_key(key), (SCOPE + "." + payload).encode("ascii"), hashlib.sha256).digest())


def issue(key, url, version, *, now=None):
    now = int(time.time()) if now is None else now
    if type(version) is not int or version <= 0:
        raise ValueError("Invalid Android versionCode.")
    claims = dict(aud=endpoint(url), app=APP, version=version, scope=SCOPE, iat=now,
                  exp=now + LIFETIME, jti=secrets.token_hex(16))
    payload = _encode(json.dumps(claims, ensure_ascii=True, sort_keys=True, separators=(",", ":")).encode())
    return payload + "." + _tag(key, payload)


def verify(token, key, url, version, *, now=None):
    """Server check. The URL and allowed version come from trusted server configuration."""
    now = int(time.time()) if now is None else now
    if not isinstance(token, str) or not 1 <= len(token) <= MAX_SIZE or token.count(".") != 1:
        raise ValueError(_BAD)
    payload, mac = token.split(".")
    if not _ALPHABET.fullmatch(payload) or not _ALPHABET.fullmatch(mac):
        raise ValueError(_BAD)
    if not hmac.compare_digest(mac, _tag(key, payload)):
        raise ValueError(_BAD)
    raw = base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4))
    claims = json.loads(raw)
    if (not isinstance(claims, dict) or set(claims) != {"aud","app","version","scope","iat","exp","jti"}
            or claims["aud"] != endpoint(url) or claims["app"] != APP or claims["scope"] != SCOPE
            or type(claims["version"]) is not int or claims["version"] != version
            or type(claims["iat"]) is not int or type(claims["exp"]) is not int
            or claims["exp"] - claims["iat"] != LIFETIME or not claims["iat"] <= now < claims["exp"]
            or not isinstance(claims["jti"], str) or not re.fullmatch(r"[0-9a-f]{32}", claims["jti"])):
        raise ValueError(_BAD)
    return claims
