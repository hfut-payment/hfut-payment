"""Offline packaging regression checks. Uses only ephemeral synthetic keys."""
import base64
import hashlib
import io
import json
from pathlib import Path
import secrets
import tempfile
import unittest
import uuid
import zipfile

from build_huixin_test import GRANT, SECRET, URL, configure, check_archive, version_code
from build_huixin_test import configure_direct, DESCRIPTOR, SDK_FILE, SDK_HASH
from build_huixin_test import configure_authorization, AUTH_ID, AUTH_DIR, AUTH_ASSET
from build_huixin_test import RETIRED, RETIRED_ASSET, validate_mode
from huixin_grant import ASSET, LIFETIME, endpoint, issue, verify
from huixin_gateway import dispatch
from sign_huixin_test import signing_input, STORE, PASSWORD, CERT, ROOT, _direct_entries


class Packaging(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.path = Path(self.temp.name)
        self.key = secrets.token_urlsafe(32)
        self.url = "https://checkout.example.invalid/huixin/v1"
        self.version = version_code()

    def archive(self, asset, extra=b"classes"):
        file = self.path / "test.apk"
        with zipfile.ZipFile(file, "w", zipfile.ZIP_DEFLATED) as z:
            if asset is not None:
                z.writestr("assets/" + ASSET, asset)
            z.writestr("classes.dex", extra)
        return file

    def test_unconfigured(self):
        env = {GRANT: "stale"}
        self.assertEqual(configure(env, self.path, self.version), ("", "", None))
        self.assertNotIn(GRANT, env)
        self.assertFalse(list(self.path.iterdir()))
        check_archive(self.archive(None), "", "", None, self.version)
        with self.assertRaises(ValueError):
            check_archive(self.archive(b"stale"), "", "", None, self.version)
        with self.assertRaises(ValueError):
            configure({}, self.path, self.version, require=True)

    def test_retired_profile(self):
        for name in RETIRED:
            for checks in (False, True):
                with self.assertRaises(ValueError) as rejected:
                    validate_mode({name: self.key}, checks)
                self.assertNotIn(self.key, str(rejected.exception))
        file = self.archive(None)
        with zipfile.ZipFile(file, "a") as output:
            output.writestr(RETIRED_ASSET, "{}")
            output.writestr(DESCRIPTOR, "fixture.Locked")
        with self.assertRaises(ValueError):
            check_archive(file, "", "", None, self.version, "fixture.Locked")
        with self.assertRaises(ValueError):
            _direct_entries(file)

    def test_form_checks_have_no_payment_configuration(self):
        validate_mode({}, checks_only=True)
        for name in (SECRET, URL, SDK_FILE, SDK_HASH, AUTH_ID, GRANT, AUTH_DIR, "HUIXIN_DIRECT_SDK_URL",
                     "HFUT_HUIXIN_DIRECT_FILE", "HFUT_HUIXIN_DIRECT_HASH"):
            with self.assertRaises(ValueError) as rejected:
                validate_mode({name: self.key}, checks_only=True)
            self.assertNotIn(self.key, str(rejected.exception))
        with self.assertRaises(ValueError):
            _direct_entries(self.archive(None))

    def sdk_fixture(self, *, aar=False, provider="fixture.Locked", implementation=True):
        binary = io.BytesIO()
        with zipfile.ZipFile(binary, "w") as jar:
            jar.writestr(DESCRIPTOR, provider)
            if implementation:
                jar.writestr("fixture/Locked.class", bytes.fromhex("cafebabe"))
        source = self.path / ("input.aar" if aar else "input.jar")
        if aar:
            with zipfile.ZipFile(source, "w") as outer:
                outer.writestr("classes.jar", binary.getvalue())
        else:
            source.write_bytes(binary.getvalue())
        return {SDK_FILE: str(source), SDK_HASH: hashlib.sha256(source.read_bytes()).hexdigest()}

    def test_direct_required(self):
        stale = {"HFUT_HUIXIN_DIRECT_FILE": "old", "HFUT_HUIXIN_DIRECT_HASH": "old"}
        self.assertIsNone(configure_direct(stale, self.path))
        self.assertFalse(stale)
        valid = self.sdk_fixture()
        for config in [{}, {SDK_FILE: valid[SDK_FILE]}, {SDK_HASH: valid[SDK_HASH]},
                       {**valid, SDK_HASH: "0"*64}, {**valid, SECRET: self.key}, {**valid, URL: self.url}]:
            with self.assertRaises(ValueError):
                configure_direct(config, self.path, True)
        for invalid in [dict(provider=""), dict(provider="fixture.Locked\nother.Other"),
                        dict(provider="invalid/foo"), dict(implementation=False)]:
            with self.assertRaises(ValueError):
                configure_direct(self.sdk_fixture(**invalid), self.path, True)

    def test_direct_packaging(self):
        for aar in (False, True):
            env = self.sdk_fixture(aar=aar)
            self.assertEqual(configure_direct(env, self.path, True), "fixture.Locked")
            self.assertEqual(set(env), {"HFUT_HUIXIN_DIRECT_FILE", "HFUT_HUIXIN_DIRECT_HASH"})
            source = Path(env["HFUT_HUIXIN_DIRECT_FILE"])
            self.assertEqual(hashlib.sha256(source.read_bytes()).hexdigest(), env["HFUT_HUIXIN_DIRECT_HASH"])
            self.assertEqual(configure(env, self.path, self.version), ("", "", None))
        out = self.archive(None)
        with self.assertRaises(ValueError):
            check_archive(out, "", "", None, self.version, "fixture.Locked")
        with zipfile.ZipFile(out, "a") as z:
            z.writestr(DESCRIPTOR, "fixture.Locked\n")
        check_archive(out, "", "", None, self.version, "fixture.Locked")
        with self.assertRaises(ValueError):
            check_archive(out, "", "", None, self.version)
        with self.assertRaises(ValueError):
            check_archive(out, "", "", None, self.version, "other.Other")

    def test_registration_optional(self):
        for provider in (None, "fixture.Locked"):
            env = {AUTH_DIR: "stale", AUTH_ID: ""}
            self.assertIsNone(configure_authorization(env, self.path, provider))
            self.assertFalse(env)
        self.assertFalse(list(self.path.iterdir()))

    def test_registration_rejected(self):
        for public_id in ("fixture\n", " ", "授权", ".prefix", "A" * 97, "bad/id", "https://example.invalid"):
            env = {AUTH_DIR: "stale", AUTH_ID: public_id}
            with self.assertRaises(ValueError) as error:
                configure_authorization(env, self.path, "fixture.Locked")
            self.assertFalse(env)
            if public_id.strip():
                self.assertNotIn(public_id, str(error.exception))
        for provider, env in [(None, {}), (None, {SECRET: self.key, URL: self.url}),
                              ("fixture.Locked", {SECRET: self.key}), ("fixture.Locked", {URL: self.url})]:
            with self.assertRaises(ValueError):
                configure_authorization({**env, AUTH_ID: "fixture"}, self.path, provider)
        self.assertFalse(list(self.path.iterdir()))

    def test_registration_packaging(self):
        public_id = "Demo-id:20.0_1" + "x" * 82
        env = {**self.sdk_fixture(), AUTH_DIR: "stale", AUTH_ID: public_id}
        provider = configure_direct(env, self.path, True)
        config = configure_authorization(env, self.path, provider)
        self.assertNotIn(AUTH_ID, env)
        self.assertEqual(json.loads(config), {"authorizationId": public_id})
        self.assertEqual((Path(env[AUTH_DIR]) / AUTH_ASSET).read_bytes(), config)
        self.assertEqual(configure(env, self.path, self.version), ("", "", None))
        for actual in (None, b"stale", config):
            out = self.archive(None)
            with zipfile.ZipFile(out, "a") as z:
                z.writestr(DESCRIPTOR, provider)
                if actual is not None:
                    z.writestr("assets/" + AUTH_ASSET, actual)
            if actual != config:
                with self.assertRaises(ValueError):
                    check_archive(out, "", "", None, self.version, provider, config)
            else:
                check_archive(out, "", "", None, self.version, provider, config)
                with self.assertRaises(ValueError):
                    check_archive(out, "", "", None, self.version, provider)

    def test_registration_without_sdk(self):
        out = self.archive(None)
        with zipfile.ZipFile(out, "a") as z:
            z.writestr("assets/" + AUTH_ASSET, b"stale")
        for expected in (None, b"stale"):
            with self.assertRaises(ValueError):
                check_archive(out, "", "", None, self.version, None, expected)

    def test_android_test_signing(self):
        self.assertIsNone(signing_input({}))
        data = {STORE: base64.b64encode(b"test-only").decode(), PASSWORD: self.key, CERT: "A" * 64}
        env = dict(data, KEEP="ok")
        self.assertEqual(signing_input(env), (b"test-only", self.key, "a" * 64))
        self.assertEqual(env, {"KEEP": "ok"})
        release = (ROOT / "scripts/release-certificate.sha256").read_text(encoding="ascii").strip()
        for bad in ({STORE: ""}, {CERT: ""}, {PASSWORD: ""}, {STORE: "**"}, {CERT: "a" * 63}, {CERT: release}):
            env = {**data, **bad}
            with self.assertRaises(ValueError) as error:
                signing_input(env)
            self.assertFalse(env)
            self.assertNotIn(self.key, str(error.exception))

    def test_incomplete(self):
        cases = [{SECRET: self.key}, {URL: self.url}, {SECRET: "bad", URL: self.url},
                 {SECRET: self.key + "\n", URL: self.url}]
        for env in cases:
            with self.assertRaises(ValueError) as error:
                configure(env, self.path, self.version)
            self.assertNotIn(self.key, str(error.exception))
            self.assertNotIn(SECRET, env)
        self.assertFalse(list(self.path.iterdir()))

    def test_address_validation(self):
        for url in ["http://checkout.example.invalid/pay", "https://localhost/pay",
                    "https://127.0.0.1/pay", "https://example.invalid:8443/pay",
                    "https://user@example.invalid/pay", "https://example.invalid/",
                    "https://a.example.invalid/../../pay", self.url + "?key=sample",
                    self.url + "#bad", "https://host.local/pay", "https://bad-.test/pay",
                    "https://example.invalid/%2e%2e/pay", self.url + "\n"]:
            with self.assertRaises(ValueError):
                endpoint(url)

    def test_secret_isolation(self):
        env = {SECRET: self.key, URL: self.url, GRANT: "stale", "KEEP": "yes"}
        key, url, asset = configure(env, self.path, self.version)
        self.assertEqual(env, {GRANT: str(self.path), "KEEP": "yes"})
        self.assertEqual((self.path / ASSET).read_bytes(), asset)
        self.assertNotIn(key.encode(), asset)
        self.assertNotIn(key.encode(), base64.urlsafe_b64decode(json.loads(asset)["grant"].split(".")[0] + "=="))
        check_archive(self.archive(asset), key, url, asset, self.version)
        for marker in (key.encode(), base64.b64encode(key.encode()), key.encode("utf-16le")):
            with self.assertRaises(ValueError):
                check_archive(self.archive(asset, marker), key, url, asset, self.version)
        for other in (None, b"invalid"):
            with self.assertRaises(ValueError):
                check_archive(self.archive(other), key, url, asset, self.version)

    def test_authorization(self):
        start = 1700000000
        token = issue(self.key, self.url, self.version, now=start)
        self.assertNotEqual(token, issue(self.key, self.url, self.version, now=start))
        for moment in (start, start + LIFETIME - 1):
            claims = verify(token, self.key, self.url, self.version, now=moment)
            self.assertEqual(claims["exp"], start + LIFETIME)
        for moment in (start - 1, start + LIFETIME):
            with self.assertRaises(ValueError):
                verify(token, self.key, self.url, self.version, now=moment)
        for bad in ("", token + "\n", "invalid", token[:-1], token + ".", token.split(".")[0] + "." + "0" * 43):
            with self.assertRaises(ValueError):
                verify(bad, self.key, self.url, self.version, now=start)
        for key, url, version in ((self.key + "1", self.url, self.version),
                                  (self.key, self.url + "2", self.version),
                                  (self.key, self.url, self.version + 1)):
            with self.assertRaises(ValueError):
                verify(token, key, url, version, now=start)

    def test_gateway_gate(self):
        token = issue(self.key, self.url, self.version)
        args = dict(authorization="Bearer " + token, key=self.key, url=self.url,
                    version=self.version, provider=None, session="sample")
        terms = dict(service="electric", item="414", target="300123111", cents=125, account="fixture")
        def call(fields, **changes):
            request = dict(operation="order", requestId=str(uuid.uuid4()), data=fields)
            return dispatch(**{**args, "body": json.dumps(request).encode(), **changes})[0]
        self.assertEqual(call(terms), 503)
        self.assertEqual(call(terms, authorization=""), 401)
        self.assertEqual(call(terms, key=self.key + "x"), 401)
        self.assertEqual(call(terms, session=""), 401)
        self.assertEqual(call(terms, body=b'{"data": {}, "data": {}}'), 400)
        self.assertEqual(call(terms, body=b"x" * 25000), 400)
        for change in [dict(item="417"), dict(target="wrong"), dict(cents=False), dict(cents=99901),
                       dict(cents=1.25), dict(password="not-accepted"), dict(service="network")]:
            self.assertEqual(call(dict(terms, **change)), 400)

    def test_gateway_requires_verified_settlement(self):
        token = issue(self.key, self.url, self.version)
        terms = dict(service="network", item="417", target="current", cents=83, account="fixture", orderid="sample")
        data = dict(terms, keyboardId="demo", mappedPassword="123456")
        rid = str(uuid.uuid4())
        req = json.dumps(dict(operation="settle", requestId=rid, data=data)).encode()
        calls = []
        class Fixture:
            order = keyboard = None
            result = None
            def settle(self, **kwargs):
                calls.append(kwargs["request_id"])
                return self.result
        fixture = Fixture()
        def send():
            return dispatch(authorization="Bearer " + token, session="fixture", body=req,
                            key=self.key, url=self.url, version=self.version, provider=fixture)
        final = dict(terms, paid=True, state="SETTLED", sensitive="should-not-leave-provider")
        for result in [None, {"success": True}, dict(final, paid=False), dict(final, cents=84),
                       dict(final, state="ACCEPTED"), dict(final, orderid="mismatch")]:
            fixture.result = result
            status, body = send()
            self.assertEqual((status, body), (502, {"success":False}))
        fixture.result = final
        status, body = send()
        self.assertEqual(status, 200)
        self.assertEqual(body["requestId"], rid)
        self.assertEqual(body["data"], dict(terms, paid=True, state="SETTLED"))
        self.assertEqual(calls, [rid] * 7)


if __name__ == "__main__":
    unittest.main()
