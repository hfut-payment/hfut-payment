"""payfor beta.5 approval service. WSGI behind a trusted TLS terminator.

This is the project's proposed two-party test contract, not a vendor endpoint.
Only authenticated, typed campus tickets are accepted. There is no general
signing API, user session, payment password, external request or debit here.
"""
import base64
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
import sqlite3
import time
from urllib.parse import urlsplit

if __package__:
    from .huixin_grant import APP, endpoint
else:
    from huixin_grant import APP, endpoint

PROFILE = "HUIXIN_APPROVAL_PROFILE"
KEY = "HUIXIN_APPROVAL_KEY"
ASSET = "huixin-approval.json"
PROTOCOL = "payfor.approval.test.v1"
MAX_LIFE = 90
MAX_BODY = 1024
_TICKET = re.compile(
    r"v1\.(connect|order)\.([0-9a-f]{64})\.([1-9][0-9]{9})\.([1-9][0-9]{9})\."
    r"([0-9a-f]{32})\.([0-9a-f]{64})\.([0-9a-f]{64})\.([0-9a-f]{64})"
)


def _unique(pairs):
    obj = dict(pairs)
    if len(obj) != len(pairs):
        raise ValueError("Duplicate field.")
    return obj


def profile(raw):
    """This public, build-bound profile contains no authorizations or key material."""
    try:
        if not isinstance(raw, str) or not 0 < len(raw) <= 1400:
            raise ValueError
        row = json.loads(raw, object_pairs_hook=_unique)
        if not isinstance(row, dict) or set(row) != {"registration", "campus", "signer"}:
            raise ValueError
        if (not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_.:-]{0,95}", row["registration"])
                or re.fullmatch(r"[a-zA-Z0-9_-]{43}", row["registration"])):
            raise ValueError
        hosts = []
        for field in ("campus", "signer"):
            url = endpoint(row[field])
            host = urlsplit(url).hostname
            if not host or host.endswith(".onion"):
                raise ValueError
            hosts.append(host)
        campus, signer = hosts
        # No runtime host selection. Reserved example names are only for offline integration tests.
        if (campus == signer or not campus.endswith((".hfut.edu.cn", ".example.invalid")) or
                campus.endswith(".invalid") != signer.endswith(".invalid")):
            raise ValueError
        return row
    except (ValueError, TypeError, RecursionError):
        raise ValueError("Invalid public HUIXIN_APPROVAL_PROFILE. Check both HTTPS origins and registration.") from None


def fingerprint(row):
    values = [PROTOCOL, APP, row["registration"], row["campus"], row["signer"]]
    return hashlib.sha256("\n".join(values).encode("ascii")).hexdigest()


def _decode(value):
    if not isinstance(value, str) or not re.fullmatch(r"[a-zA-Z0-9_-]{43}", value):
        raise ValueError("Expected the dedicated server-only test approval key.")
    key = base64.urlsafe_b64decode(value + "=")
    if base64.urlsafe_b64encode(key)[:-1].decode("ascii") != value:
        raise ValueError("Invalid server-only key encoding.")
    return key


def _derive(key, role):
    return hmac.digest(key, (PROTOCOL + "/" + role).encode("ascii"), "sha256")


class ApprovalService:
    """One deployment and durable SQLite database per registered pair of parties."""
    def __init__(self, registration, secret, db_path, *, clock=time.time):
        settings = profile(registration)
        self.path = urlsplit(settings["signer"]).path
        self.audience = fingerprint(settings)
        root = _decode(secret)
        self._check = _derive(root, "campus-ticket")
        self._sign = _derive(root, "service-proof")
        self.clock = clock
        self.db = Path(db_path).resolve()
        if not self.db.parent.is_dir() or str(db_path) in ("", ":memory:"):
            raise ValueError("Persistent approval database required.")
        with self._open() as connection:
            connection.execute("CREATE TABLE IF NOT EXISTS used ("
                               "nonce TEXT PRIMARY KEY, reference TEXT NOT NULL UNIQUE, expires INTEGER NOT NULL)")
            connection.execute("CREATE INDEX IF NOT EXISTS used_expires ON used(expires)")
        connection.close()

    def _open(self):
        return sqlite3.connect(self.db, timeout=2)

    def _consume(self, kind, nonce, reference, exp):
        db = self._open()
        try:
            with db:
                db.execute("BEGIN IMMEDIATE")
                now = int(self.clock())
                if now >= exp:
                    return False
                db.execute("DELETE FROM used WHERE expires <= ?", (now,))
                # A connection test never authorizes a charge. A payment reference is single-use
                # across requests, restarts and fresh tickets for the same order.
                until = exp if kind == "connect" else now + 86400
                db.execute("INSERT INTO used VALUES(?,?,?)", (nonce, kind + ":" + reference, until))
            return True
        except sqlite3.IntegrityError:
            return False
        finally:
            db.close()

    def handle(self, raw):
        failure = {"ok": False}
        if not isinstance(raw, bytes) or not 0 < len(raw) <= MAX_BODY:
            return 400, failure
        try:
            body = json.loads(raw.decode("ascii"), object_pairs_hook=_unique)
            if not isinstance(body, dict) or set(body) != {"ticket"}:
                return 400, failure
            ticket = body["ticket"]
            parsed = _TICKET.fullmatch(ticket)
        except (ValueError, TypeError, RecursionError):
            return 400, failure
        if not parsed:
            return 400, failure
        kind, audience, issued, expires, nonce, reference, binding, tag = parsed.groups()
        part = ticket.rsplit(".", 1)[0].encode("ascii")
        expected = hmac.digest(self._check, part, "sha256").hex()
        now = int(self.clock())
        if (not hmac.compare_digest(expected, tag) or audience != self.audience or
                not int(issued) <= now < int(expires) <= int(issued) + MAX_LIFE):
            return 403, failure
        try:
            if not self._consume(kind, nonce, reference, int(expires)):
                return 409, failure
        except sqlite3.Error:
            return 503, failure
        # The proof is bound to the exact signed ticket, never a caller-supplied form or URL.
        proof = hmac.digest(self._sign, ticket.encode("ascii"), "sha256").hex()
        return 200, {"ok": True, "nonce": nonce, "proof": proof}

    def __call__(self, environ, start_response):
        status, result = 400, {"ok": False}
        try:
            size = environ.get("CONTENT_LENGTH", "")
            if (environ.get("REQUEST_METHOD") == "POST" and environ.get("wsgi.url_scheme") == "https"
                    and environ.get("SCRIPT_NAME", "") + environ.get("PATH_INFO", "") == self.path
                    and not environ.get("QUERY_STRING") and not environ.get("HTTP_TRANSFER_ENCODING")
                    and not any(environ.get("HTTP_" + name) for name in
                                ("AUTHORIZATION", "COOKIE", "X_CAMPUS_SESSION", "PROXY_AUTHORIZATION"))
                    and environ.get("CONTENT_TYPE", "").split(";")[0].strip().lower() == "application/json"
                    and re.fullmatch(r"[1-9][0-9]{0,3}", size) and int(size) <= MAX_BODY):
                body = environ["wsgi.input"].read(int(size))
                if len(body) == int(size):
                    status, result = self.handle(body)
        except Exception:
            status, result = 503, {"ok": False}
        data = json.dumps(result, separators=(",", ":")).encode("ascii")
        reason = {200: "OK", 400: "Bad Request", 403: "Forbidden",
                  409: "Conflict", 503: "Service Unavailable"}[status]
        start_response(str(status) + " " + reason, [("Content-Type", "application/json"),
                       ("Cache-Control", "no-store"), ("Content-Length", str(len(data)))])
        return [data]


def create_app():
    """WSGI factory. Mount only the configured path, with trusted HTTPS termination and rate limits."""
    return ApprovalService(os.environ[PROFILE], os.environ[KEY],
                           os.environ.get("HUIXIN_APPROVAL_DB", "huixin-orders.sqlite3"))
