"""Offline fixtures exercise the production verifier with an isolated signing key."""
from contextlib import closing
from datetime import datetime, timedelta, timezone
import json
import secrets
from pathlib import Path
import sqlite3
import tempfile
import time
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization as ser
from cryptography.hazmat.primitives.asymmetric import rsa
from google.auth import jwt
from google.auth.crypt import RSASigner

from google_monitor import create, LIFETIME, Sampler


class AccountTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        now = datetime.now(timezone.utc)
        name = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, "test")])
        cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
                .public_key(key.public_key()).serial_number(1).not_valid_before(now-timedelta(hours=1))
                .not_valid_after(now+timedelta(days=1)).sign(key, hashes.SHA256()))
        cls.signer = RSASigner(key, "fixture")
        cls.keys = json.dumps({"fixture": cert.public_bytes(ser.Encoding.PEM).decode()}).encode()

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.db = Path(temp.name)/"test.db"
        self.config = dict(owner="123", audience="test", proxy="fixture", installer_sha256="b"*64)
        self.now = int(time.time())
        self.sample = {"ts": self.now}
        self.headers = {"X-Monitor-Proxy": "fixture"}
        self.client = self.make_app()
        fetch = patch("google_monitor.Request.__call__", return_value=SimpleNamespace(status=200, data=self.keys))
        fetch.start()
        self.addCleanup(fetch.stop)

    def make_app(self, read=None):
        return create(self.config, self.db, read or (lambda view=None: self.sample),
                      clock=lambda: self.now).test_client()

    def login(self, **overrides):
        nonce = self.client.post("/google/challenge", headers=self.headers).json["nonce"]
        claims = dict(nonce=nonce, aud="test", sub="123", iss="https://accounts.google.com",
                      iat=self.now-300, exp=self.now+600, email_verified=True, email="owner@example.test")
        claims.update(overrides)
        token = jwt.encode(self.signer, claims).decode()
        self.login_headers = {**self.headers, "Authorization": "Bearer " + token, "X-Login-Nonce": nonce}
        return self.client.post("/google/login", headers=self.login_headers)

    def session(self):
        result = self.login()
        self.assertEqual(result.status_code, 200)
        return {**self.headers, "Authorization": "Bearer " + result.json["session"]}

    def test_owner_only(self):
        self.assertEqual(self.login(sub="456").status_code, 403)
        for args in (dict(iss="other"), dict(aud="other"), dict(email_verified=False),
                     dict(nonce="other"), dict(exp=self.now-100)):
            with self.subTest(args=args):
                self.assertEqual(self.login(**args).status_code, 401)

    def test_nonce_reuse_expiry_and_bad_signature(self):
        self.session()
        self.assertEqual(self.client.post("/google/login", headers=self.login_headers).status_code, 401)
        nonce = self.client.post("/google/challenge", headers=self.headers).json["nonce"]
        self.now += 181
        self.login_headers["X-Login-Nonce"] = nonce
        self.assertEqual(self.client.post("/google/login", headers=self.login_headers).status_code, 401)
        self.now -= 181
        with patch.object(jwt, "encode", return_value=b"not.a.jwt"):
            self.assertEqual(self.login().status_code, 401)

    def test_restart_logout_and_expiry(self):
        auth = self.session()
        client = self.make_app()
        result = client.get("/google/overview", headers=auth)
        self.assertEqual(result.json, dict(ts=self.now, sample_age=0))
        self.assertEqual(result.headers["Cache-Control"], "no-store")
        self.assertNotIn(auth["Authorization"][7:].encode(), self.db.read_bytes())
        self.assertEqual(client.post("/google/logout", headers=auth).status_code, 204)
        self.assertEqual(client.get("/google/overview", headers=auth).status_code, 401)
        auth = self.session()
        self.now += LIFETIME
        self.assertEqual(client.get("/google/overview", headers=auth).status_code, 401)

    def test_stale_and_owner_change(self):
        auth = self.session()
        self.now += 46
        self.assertEqual(self.client.get("/google/overview", headers=auth).status_code, 503)
        self.config["owner"] = "999"
        self.assertEqual(self.make_app().get("/google/overview", headers=auth).status_code, 401)

    def test_no_other_access(self):
        self.assertEqual(self.client.post("/google/challenge").status_code, 404)
        self.assertEqual(self.client.get("/google/overview", headers=self.headers).status_code, 401)
        auth = self.session()
        self.assertEqual(self.client.get("/api/stats", headers=auth).status_code, 404)
        self.assertEqual(self.client.post("/google/overview", headers=auth).status_code, 405)

    def test_aggregate_only(self):
        sampler = Sampler()
        sampler.sample()
        sampler.sample()
        data = sampler.read()
        self.assertEqual(len(data["live_history"]), 2)
        self.assertEqual(len(data["points"]), 1)
        self.assertNotIn("procs", data)
        self.assertTrue(all(x is None for x in data["sessions"] or []))

    def assert_views(self, auth):
        complete = self.client.get("/google/overview", headers=auth).json
        fields = {"points", "live_history", "network"}
        self.assertTrue(fields.issubset(complete))
        for view, wanted in (("summary", set()), ("history", {"points", "live_history"}),
                             ("network", {"network"})):
            with self.subTest(view=view):
                result = self.client.get("/google/overview", headers={**auth, "X-VM-View": view})
                self.assertEqual(result.status_code, 200)
                self.assertEqual(result.json, {k: v for k, v in complete.items() if k not in fields-wanted})
        bad = self.client.get("/google/overview", headers={**auth, "X-VM-View": "unknown"})
        self.assertEqual(bad.status_code, 400)

    def test_local_directory_and_overview_views(self):
        sampler = Sampler()
        for ts in (self.now-2, self.now):
            sampler.history.append(dict(ts=ts, hostname="Local", cpu=dict(pct=9), ram=dict(pct=12),
                                        down_bps=20, up_bps=10))
        self.client = self.make_app(sampler.read)
        auth = self.session()
        with patch("google_monitor.time.time", return_value=self.now):
            self.assert_views(auth)
        # A summary or directory read must not even iterate the stored history.
        with patch.multiple(sampler.history, minutes=None, live=None, network=None):
            directory = self.client.get("/google/machines", headers=auth)
            self.assertEqual(directory.json["machines"][0]["cpu"], 9)
            result = self.client.get("/google/overview", headers={**auth, "X-VM-View": "summary"})
            self.assertEqual(result.json["ram"]["pct"], 12)

    def start_vm(self, auth):
        windows = {**self.headers, "Authorization": "Bearer " + secrets.token_urlsafe(32)}
        ticket = self.client.post("/google/invite", headers=auth).json["ticket"]
        body = {"name":"Remote", "ticket":ticket}
        result = self.client.post("/google/start", headers=windows, json=body)
        self.assertEqual(self.client.post("/google/start", headers=windows, json=body).status_code, 410)
        self.assertEqual(result.status_code, 200)
        return windows, result.json["code"]

    def test_account_directory_and_revocation(self):
        self.config["shared_accounts"] = True
        self.sample.update(hostname="Local", cpu=dict(pct=9), ram=dict(pct=12))
        local = self.session()
        second = self.login(sub="456", email="second@example.test")
        other = {**self.headers, "Authorization":"Bearer " + second.json["session"]}
        self.assertEqual(self.client.get("/google/machines", headers=other).json["machines"], [])
        self.assertEqual(self.client.get("/google/overview", headers=other).status_code, 404)
        windows, code = self.start_vm(other)
        self.assertTrue(self.client.post("/google/status", headers=windows).json["pending"])
        self.assertEqual(self.client.post("/google/claim", headers={**local, "X-VM-Link":code}).status_code, 410)
        claim = {**other, "X-VM-Link":code}
        vm = self.client.post("/google/claim", headers=claim).json["id"]
        self.assertEqual(self.client.post("/google/claim", headers=claim).status_code, 410)
        self.assertEqual(self.client.post("/google/status", headers=windows).json["email"], "second@example.test")
        self.assertEqual(self.client.get("/google/overview", headers={**local, "X-VM-Id":vm}).status_code, 404)
        self.assertEqual([x["id"] for x in self.client.get("/google/machines", headers=local).json["machines"]], ["local"])
        self.assertEqual(self.client.get("/google/machines", headers=windows).status_code, 401)
        body = dict(ts=self.now, uptime=200, total=1000, used=250, disks=[dict(mount="C",free=25,total=100)],
                    cpu=30, count=2, down=10, up=12, extra="discard")
        self.assertEqual(self.client.post("/google/publish", headers=other, json=body).status_code, 401)
        self.assertEqual(self.client.post("/google/publish", headers=windows, json=body).status_code, 204)
        self.assertEqual(self.client.post("/google/publish", headers=windows, json=body).status_code, 409)
        self.now += 2
        self.assertEqual(self.client.post("/google/publish", headers=windows, json=dict(body,ts=self.now)).status_code, 204)
        self.assertTrue(self.client.get("/google/machines", headers=other).json["machines"][0]["online"])
        view = {**other, "X-VM-Id":vm}
        self.assert_views(view)
        data = self.client.get("/google/overview", headers=view).json
        self.assertEqual(data["ram"]["pct"], 25)
        self.assertEqual(data["network"]["points"][0]["down_bytes"], 20)
        self.assertNotIn("extra", data)
        self.now += 46
        self.assertFalse(self.client.get("/google/machines", headers=other).json["machines"][0]["online"])
        self.assertEqual(self.client.get("/google/overview", headers=view).status_code, 503)
        client = self.make_app()
        self.assertEqual(client.get("/google/machines", headers=other).json["machines"][0]["id"], vm)
        self.assertEqual(client.post("/google/unlink", headers=windows).status_code, 204)
        self.assertEqual(client.get("/google/overview", headers=view).status_code, 404)
        self.assertEqual(client.post("/google/publish", headers=windows, json=body).status_code, 401)

    def test_ticket_expiry_and_unauthenticated_claim(self):
        auth = self.session()
        windows, code = self.start_vm(auth)
        self.assertEqual(self.client.post("/google/claim", headers={**self.headers,"X-VM-Link":code}).status_code, 401)
        self.now += 601
        self.assertEqual(self.client.post("/google/claim", headers={**auth,"X-VM-Link":code}).status_code, 410)
        self.assertEqual(self.client.post("/google/status", headers=windows).status_code, 410)

    def test_ticket_status_and_recovery(self):
        self.config["shared_accounts"] = True
        auth = self.session()
        first = self.client.post("/google/invite", headers=auth).json
        self.assertFalse(first["pending"])
        self.assertTrue(first["can_download"])
        self.assertEqual(first["expires_in"], 600)
        self.now += 13
        windows = {**self.headers, "Authorization": "Bearer " + secrets.token_urlsafe(32)}
        start = self.client.post("/google/start", headers=windows, json=dict(name="VM", ticket=first["ticket"]))
        self.assertEqual(start.json["expires_in"], 587)
        self.now += 3
        pending = self.client.post("/google/invite", headers=auth).json
        self.assertTrue(pending["pending"])
        self.assertEqual(pending["expires_in"], 584)
        self.assertEqual(self.client.post("/google/status", headers=windows).json, dict(pending=True))

        def status(ticket):
            return self.client.post("/google/status", headers={**windows, "X-VM-Link": ticket})

        code = start.json["code"]
        self.assertEqual(status(first["ticket"]).json, dict(pending=True, code=code, expires_in=584))
        self.assertEqual(status("invalid").status_code, 400)
        second = self.client.post("/google/invite", headers=self.session()).json["ticket"]
        self.assertEqual(status(second).status_code, 409)
        claim = self.client.post("/google/claim", headers={**auth, "X-VM-Link": code})
        self.assertEqual(status(second).json["id"], claim.json["id"])
        self.assertEqual(status(first["ticket"]).status_code, 400)
        other = self.login(sub="456", email="other@example.test")
        other_auth = {**self.headers, "Authorization": "Bearer " + other.json["session"]}
        foreign = self.client.post("/google/invite", headers=other_auth).json["ticket"]
        self.assertEqual(status(foreign).status_code, 409)
        self.client.post("/google/unlink", headers=windows)
        self.assertEqual(status(second).status_code, 410)

    def test_download_retries_and_exhaustion(self):
        auth = self.session()
        archive = self.db.parent / "windows.zip"
        archive.write_bytes(b"fixture")
        self.config["archive"] = archive

        def invite():
            return self.client.post("/google/invite", headers=auth).json

        def exhaust(ticket):
            headers = {**self.headers, "X-VM-Link": ticket}
            for expected in (200, 200, 200, 404):
                with self.client.get("/google/windows.zip", headers=headers) as response:
                    self.assertEqual(response.status_code, expected)

        original = invite()["ticket"]
        exhaust(original)
        replacement = invite()
        self.assertNotEqual(replacement["ticket"], original)
        self.assertTrue(replacement["can_download"])
        windows, code = self.start_vm(auth)
        exhaust(replacement["ticket"])
        pending = invite()
        self.assertEqual(pending["ticket"], replacement["ticket"])
        self.assertFalse(pending["can_download"])
        self.assertTrue(pending["pending"])
        self.assertEqual(self.client.post("/google/claim", headers={**auth, "X-VM-Link": code}).status_code, 200)
        self.assertIn("id", self.client.post("/google/status", headers=windows).json)

    def test_claim_capacity(self):
        auth = self.session()
        _, code = self.start_vm(auth)
        for count, owner in ((32, "123"), (256, "other")):
            with self.subTest(count=count), closing(sqlite3.connect(self.db)) as conn:
                with conn:
                    conn.execute("DELETE FROM machines")
                    conn.executemany("INSERT INTO machines VALUES(?,?,?,?)",
                                     ((str(i), owner, "VM", str(i)) for i in range(count)))
                response = self.client.post("/google/claim", headers={**auth, "X-VM-Link": code})
                self.assertEqual(response.status_code, 507)

    def test_command_is_session_bound_and_limited(self):
        auth = self.session()
        windows, code = self.start_vm(auth)
        self.assertRegex(code, r"^[0-9]{6}$")
        another = self.session()
        self.assertEqual(self.client.post("/google/claim", headers={**another, "X-VM-Link":code}).status_code, 410)
        for expected in [422, 422, 422, 422, 429]:
            result = self.client.post("/google/claim", headers={**auth, "X-VM-Link":"wrong"})
            self.assertEqual(result.status_code, expected)
        self.assertEqual(self.client.post("/google/claim", headers={**auth, "X-VM-Link":code}).status_code, 410)
        self.assertEqual(self.client.post("/google/status", headers=windows).status_code, 410)

    def test_refresh_and_logout_cancel_pending_commands(self):
        auth = self.session()
        old = self.client.post("/google/invite", headers=auth).json
        self.assertEqual(self.client.post("/google/invite", headers=auth).json, old)
        new = self.client.post("/google/invite", headers={**auth,"X-VM-Link":"new"}).json
        self.assertNotEqual(new["ticket"], old["ticket"])
        self.assertEqual(self.client.post("/google/start", headers=auth, json=dict(name="VM",ticket=old["ticket"])).status_code,410)
        windows, _ = self.start_vm(auth)
        self.client.post("/google/logout", headers=auth)
        self.assertEqual(self.client.post("/google/status", headers=windows).status_code, 410)

    def test_invalid_publisher_measurements(self):
        auth = self.session()
        windows, code = self.start_vm(auth)
        self.assertEqual(self.client.post("/google/claim", headers={**auth,"X-VM-Link":code}).status_code, 200)
        body = dict(ts=self.now, uptime=200, total=1000, used=250, disks=[], cpu=30, count=2)
        for bad in (dict(ts=self.now-80),dict(cpu=101),dict(count=-1),dict(used=2000),dict(disks=["invalid"])):
            self.assertEqual(self.client.post("/google/publish", headers=windows, json={**body,**bad}).status_code, 400)
