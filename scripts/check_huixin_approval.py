"""No network calls. All tickets, keys and URLs below are generated local test data."""
import base64
from concurrent.futures import ThreadPoolExecutor
import hashlib
import hmac
from io import BytesIO
import json
from pathlib import Path
import secrets
import tempfile
import unittest
import zipfile

from build_huixin_test import (AUTH_ID, DESCRIPTOR, PROFILE_DIR, SDK_FILE, SDK_HASH, SECRET,
                               URL, check_archive, configure_approval, version_code)
from huixin_approval import ASSET, ApprovalService, KEY, PROFILE, PROTOCOL, fingerprint, profile


CONFIG = dict(registration="test-approval", campus="https://campus.example.invalid/test/v1",
              signer="https://approver.example.invalid/approve")
RAW = json.dumps(CONFIG)


class ApprovalTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.db = self.root / "test.sqlite"
        self.key = secrets.token_bytes(32)
        self.secret = base64.urlsafe_b64encode(self.key).decode().rstrip("=")
        self.now = 1800000000
        self.service = ApprovalService(RAW, self.secret, self.db, clock=lambda: self.now)

    def ticket(self, **changes):
        fields = dict(version="v1", kind="order", audience=fingerprint(CONFIG),
                      issued=str(self.now), expires=str(self.now+60), nonce=secrets.token_hex(16),
                      reference=secrets.token_hex(32), binding=secrets.token_hex(32))
        fields.update(changes)
        body = ".".join(fields.values())
        key = hmac.digest(self.key, (PROTOCOL + "/campus-ticket").encode(), "sha256")
        return body + "." + hmac.digest(key, body.encode(), "sha256").hex()

    def call(self, ticket, **extras):
        return self.service.handle(json.dumps({"ticket": ticket, **extras}).encode())

    def test_proof_and_replay(self):
        for kind in ("connect", "order"):
            ticket = self.ticket(kind=kind)
            status, reply = self.call(ticket)
            self.assertEqual(status, 200)
            key = hmac.digest(self.key, (PROTOCOL+"/service-proof").encode(), "sha256")
            proof = hmac.digest(key, ticket.encode(), "sha256").hex()
            self.assertEqual(reply, {"ok": True, "proof": proof, "nonce": ticket.split(".")[5]})
            self.assertEqual(self.call(ticket), (409, {"ok": False}))
            self.assertEqual(self.call(proof)[0], 400)

    def test_restart_and_duplicate_order(self):
        reference = secrets.token_hex(32)
        ticket = self.ticket(reference=reference)
        self.assertEqual(self.call(ticket)[0], 200)
        self.now += 180
        self.service = ApprovalService(RAW, self.secret, self.db, clock=lambda: self.now)
        self.assertEqual(self.call(ticket)[0], 403)
        self.assertEqual(self.call(self.ticket(reference=reference))[0], 409)
        self.assertEqual(self.call(self.ticket())[0], 200)

    def test_concurrent_calls(self):
        ref = secrets.token_hex(32)
        tickets = [self.ticket(reference=ref) for _ in range(8)]
        with ThreadPoolExecutor(max_workers=8) as pool:
            statuses = sorted(status for status, _ in pool.map(self.call, tickets))
        self.assertEqual(statuses, [200] + [409] * 7)

    def test_wrong_issuer_purpose_time_or_binding(self):
        ticket = self.ticket()
        for rejected in (self.ticket(audience=secrets.token_hex(32)), self.ticket(issued=str(self.now + 4)),
                         self.ticket(expires=str(self.now)), self.ticket(expires=str(self.now + 91)),
                         ticket[:-1]+("0" if ticket[-1] != "0" else "1"), ticket.replace("order", "connect")):
            self.assertEqual(self.call(rejected), (403, {"ok": False}))
        for field in ("nonce", "reference", "binding", "kind"):
            self.assertEqual(self.call(self.ticket(**{field: "anything"}))[0], 400)
        self.assertEqual(self.call(ticket)[0], 200)
        self.assertEqual(self.call(self.ticket(nonce=ticket.split(".")[5]))[0], 409)

    def test_no_arbitrary_signing_or_user_data(self):
        ticket = self.ticket()
        for name in ("password", "mappedPassword", "data", "target", "form", "url", "session", "message"):
            self.assertEqual(self.call(ticket, **{name: "synthetic"}), (400, {"ok": False}))
        for raw in (b'{"ticket":"a","ticket":"b"}', b'{"ticket":true}', b'{}', b'null', b'\xff', b'x'*1025):
            self.assertEqual(self.service.handle(raw), (400, {"ok": False}))
        self.assertEqual(self.call(ticket)[0], 200)

    def test_wsgi_isolation(self):
        ticket = self.ticket()
        data = json.dumps({"ticket": ticket}).encode()
        def run(**extras):
            env = {"REQUEST_METHOD": "POST", "wsgi.url_scheme": "https", "PATH_INFO": "/approve",
                   "CONTENT_TYPE": "application/json", "CONTENT_LENGTH": str(len(data)),
                   "wsgi.input": BytesIO(data), **extras}
            out = []
            payload = b"".join(self.service(env, lambda code, h: out.append((code, dict(h)))))
            self.assertEqual(out[0][1]["Cache-Control"], "no-store")
            self.assertNotIn(self.secret.encode(), payload)
            return int(out[0][0][:3])
        for bad in ({"wsgi.url_scheme": "http"}, {"REQUEST_METHOD": "GET"}, {"QUERY_STRING": "key"},
                    {"HTTP_AUTHORIZATION": "session"}, {"HTTP_X_CAMPUS_SESSION": "test"},
                    {"CONTENT_LENGTH": "65535"}, {"CONTENT_TYPE": "text/plain"},
                    {"PATH_INFO": "/wrong"}, {"HTTP_COOKIE": "user"}, {"HTTP_TRANSFER_ENCODING": "chunked"}):
            self.assertEqual(run(**bad), 400)
        self.assertEqual(run(), 200)
        self.assertEqual(run(), 409)

    def test_server_key_isolation(self):
        for invalid in ("", "abc", "test\n", self.secret+"=", self.secret[:-1], None):
            with self.assertRaises(ValueError):
                ApprovalService(RAW, invalid, self.db)
        for key in (self.secret, "invalid"):
            env = {PROFILE: RAW, KEY: key}
            with self.assertRaises(ValueError) as error:
                configure_approval(env, self.root)
            self.assertNotIn(key, str(error.exception))
            self.assertNotIn(KEY, env)
        self.assertFalse((self.root / "public-profile").exists())

    def test_profile_validation(self):
        for changes in (dict(campus="http://campus.example.invalid/test"),
                        dict(campus="https://unapproved.example.org/test", signer="https://signer.example.org/test"),
                        dict(campus="https://hfut.edu.cn.other.invalid/test"),
                        dict(signer=CONFIG["campus"]+"/other"), dict(signer="https://127.0.0.1/api"),
                        dict(signer=CONFIG["signer"]+"?key=secret"), dict(signer=CONFIG["signer"]+"/../login"),
                        dict(registration="bad/id"), dict(registration=self.secret), dict(secret=self.secret)):
            with self.assertRaises(ValueError) as error:
                profile(json.dumps({**CONFIG, **changes}))
            self.assertNotIn(self.secret, str(error.exception))
        for raw in ("", "[]", "null", '{"campus":"a","campus":"b"}', RAW + "\x00"):
            with self.assertRaises(ValueError):
                profile(raw)
        with self.assertRaises(ValueError):
            configure_approval({PROFILE: RAW, "GITHUB_ACTIONS": "true"}, self.root)

    def test_channel_exclusion(self):
        env = {PROFILE_DIR: "stale"}
        self.assertIsNone(configure_approval(env, self.root))
        self.assertFalse(env)
        with self.assertRaises(ValueError):
            configure_approval({}, self.root, required=True)
        for name in (SDK_FILE, SDK_HASH, AUTH_ID, SECRET, URL):
            with self.assertRaises(ValueError):
                configure_approval({name: "stale", PROFILE: RAW}, self.root)

    def test_archive(self):
        env = {PROFILE: RAW, PROFILE_DIR: "stale"}
        value = configure_approval(env, self.root, required=True)
        self.assertEqual(set(env), {PROFILE_DIR})
        self.assertEqual((Path(env[PROFILE_DIR]) / ASSET).read_bytes(), value)
        self.assertEqual(json.loads(value), CONFIG)
        apk = self.root / "app.apk"
        def check(approval):
            check_archive(apk, "", "", None, version_code(), approval=approval)
        for asset in (None, b"old", value):
            with zipfile.ZipFile(apk, "w") as output:
                if asset:
                    output.writestr("assets/"+ASSET, asset)
            if asset != value:
                with self.assertRaises(ValueError):
                    check(value)
            else:
                check(value)
                with self.assertRaises(ValueError):
                    check(None)
        with zipfile.ZipFile(apk, "a") as output:
            output.writestr(DESCRIPTOR, "fixture.Legacy")
        with self.assertRaises(ValueError):
            check(value)


if __name__ == "__main__":
    unittest.main()
