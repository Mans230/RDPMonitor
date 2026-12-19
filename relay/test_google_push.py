"""Synthetic sessions and service identity. All OAuth and FCM traffic is intercepted."""
from contextlib import closing
import hashlib
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest
from unittest.mock import patch

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from flask import Flask, abort, request
from requests import Response, Timeout

import google_push


def response(status, body):
    result = Response()
    result.status_code = status
    result._content = json.dumps(body).encode()
    return result


def unregistered():
    detail = {"@type": "type.googleapis.com/google.firebase.fcm.v1.FcmError",
              "errorCode": "UNREGISTERED"}
    return response(404, {"error": {"details": [detail]}})


def digest_of(token):
    return hashlib.sha256(token.encode()).hexdigest()


class GooglePushTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        cls.identity = dict(type="service_account", project_id="fixture-app",
                            client_email="relay@example.test", token_uri="https://oauth2.googleapis.com/token",
                            private_key=key.private_bytes(serialization.Encoding.PEM,
                                serialization.PrivateFormat.PKCS8, serialization.NoEncryption()).decode())

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.database = Path(temp.name) / "fixture.db"
        credentials = Path(temp.name) / "fixture.json"
        credentials.write_text(json.dumps(self.identity))
        self.config = {"fcm_credentials": str(credentials)}
        self.now = 100
        self.sql("CREATE TABLE sessions (digest TEXT PRIMARY KEY, owner TEXT, expires INTEGER)")
        for session, owner in [("a", "one"), ("b", "one"), ("c", "two")]:
            self.sql("INSERT INTO sessions VALUES (?,?,?)", digest_of(session), owner, 200)
        network = patch("requests.sessions.Session.request", side_effect=self.intercept)
        self.network = network.start()
        self.addCleanup(network.stop)
        self.messages = []
        self.deliver = lambda: response(200, {"name": "ok"})
        self.start(self.config)

    def intercept(self, method, url, **kwargs):
        self.assertEqual(method.upper(), "POST")
        self.assertEqual(kwargs["timeout"], 5)
        self.assertFalse(kwargs["allow_redirects"])
        if url == "https://oauth2.googleapis.com/token":
            return response(200, dict(access_token="fixture-access", expires_in=3600))
        self.assertEqual(url, "https://fcm.googleapis.com/v1/projects/fixture-app/messages:send")
        self.assertEqual(kwargs["headers"]["authorization"], "Bearer fixture-access")
        self.messages.append(kwargs["json"]["message"])
        return self.deliver()

    def sql(self, query, *args):
        with closing(sqlite3.connect(self.database)) as conn, conn:
            return conn.execute(query, args).fetchall()

    def start(self, config):
        app = Flask(__name__)
        app.testing = True

        def digest():
            return digest_of(request.headers.get("Authorization", "").removeprefix("Bearer "))

        def account(conn):
            row = conn.execute("SELECT owner FROM sessions WHERE digest=? AND expires>?",
                               (digest(), self.now)).fetchone()
            if not row:
                abort(401)
            return row[0]

        self.push = google_push.install(app, config, self.database, account, digest, lambda: self.now)
        self.client = app.test_client()

    def register(self, session, token, expected=204):
        headers = {"Authorization": "Bearer " + session}
        if token is not None:
            headers["X-Push-Token"] = token
        result = self.client.post("/google/push", headers=headers)
        self.assertEqual(result.status_code, expected)
        if expected == 204:
            self.assertEqual(result.data, b"")

    def delete(self, session, expected=204):
        result = self.client.delete("/google/push", headers={"Authorization": "Bearer " + session})
        self.assertEqual(result.status_code, expected)

    def test_auth_validation_and_opt_out_without_provider(self):
        for token in [None, "", "a", "f" * 4097, "bad " * 20, "a,b" * 20]:
            self.register("a", token, 400)
        self.register("unknown", "x" * 80, 401)
        self.delete("unknown", 401)
        self.register("a", "x" * 80)
        for config in [{}, {"fcm_credentials": "relative"}, {"fcm_credentials": str(self.database)}]:
            self.start(config)
            self.assertFalse(self.push.available)
            self.push.send("one", "opened")
            self.register("a", "x" * 80, 503)
            self.delete("a")
        self.assertEqual(self.sql("SELECT * FROM google_push"), [])
        self.network.assert_not_called()

    def test_real_proxy_guard_health_and_logout(self):
        from google_monitor import create
        config = dict(self.config, owner="one", audience="fixture", proxy="fixture")
        app = create(config, self.database, lambda view: None, clock=lambda: self.now)
        client = app.test_client()
        token = "F" * 43
        self.sql("INSERT INTO sessions VALUES (?,?,?)", digest_of(token), "one", 200)
        headers = {"Authorization": "Bearer " + token, "X-Push-Token": "r" * 80}
        self.assertEqual(client.post("/google/push", headers=headers).status_code, 404)
        headers["X-Monitor-Proxy"] = "fixture"
        self.assertEqual(client.post("/google/push", headers=headers, data=b"x").status_code, 400)
        self.assertEqual(client.post("/google/push", headers=headers).status_code, 204)
        app.extensions["fleet"].tick()
        health = client.get("/google/health", headers=headers)
        self.assertEqual(health.status_code, 200)
        self.assertTrue(health.json["push_available"])
        self.assertNotIn(b"r" * 80, health.data)
        self.assertEqual(client.delete("/google/push", headers=headers).status_code, 204)
        self.assertEqual(self.sql("SELECT * FROM google_push"), [])
        self.assertEqual(client.post("/google/push", headers=headers).status_code, 204)
        self.assertEqual(client.post("/google/logout", headers=headers).status_code, 204)
        self.assertEqual(self.sql("SELECT * FROM google_push"), [])
        self.assertEqual(client.post("/google/push", headers=headers).status_code, 401)
        self.network.assert_not_called()

    def test_restart_token_refresh_and_session_scoping(self):
        self.assertEqual(google_push._binding(digest_of("a")), "Txue8qnRRZ12CM9nQqj42ScFp5SdsfNlmpykn7_01yU")
        self.assertTrue(self.push.available)
        self.register("a", "x" * 80)
        self.register("a", "z" * 80)
        self.register("b", "y" * 80)
        self.register("c", "x" * 80)
        self.start(self.config)
        self.push.send("one", "acknowledged")
        self.push.send("unknown", "opened")
        self.network.assert_not_called()
        self.push.send("one", "opened")
        self.assertCountEqual([m["token"] for m in self.messages], ["z" * 80, "y" * 80])
        self.delete("a")
        self.delete("a")
        self.push.send("one", "resolved")
        self.assertEqual(len(self.messages), 3)
        self.assertEqual(self.messages[-1], dict(token="y" * 80,
            data=dict(kind="resolved", binding=google_push._binding(digest_of("b"))),
            android=dict(priority="HIGH", ttl="300s")))
        self.assertNotIn(digest_of("b"), json.dumps(self.messages))
        self.assertEqual(self.network.call_count, 4)  # One OAuth refresh, three messages.

    def test_same_installation_moves_and_logout_revokes(self):
        self.register("a", "x" * 80)
        self.register("c", "x" * 80)
        self.push.send("one", "opened")
        self.network.assert_not_called()
        self.delete("a")
        self.push.send("two", "opened")
        self.assertEqual(len(self.messages), 1)
        self.sql("DELETE FROM sessions WHERE digest=?", digest_of("c"))
        self.assertEqual(self.sql("SELECT * FROM google_push"), [])
        self.push.send("two", "resolved")
        self.assertEqual(len(self.messages), 1)

    def test_expired_session(self):
        self.register("a", "x" * 80)
        self.now = 200
        self.register("a", "x" * 80, 401)
        self.delete("a", 401)
        self.push.send("one", "opened")
        self.assertEqual(self.sql("SELECT * FROM google_push"), [])
        self.network.assert_not_called()

    def test_transient_and_ambiguous_errors_keep_tokens_and_continue(self):
        self.register("a", "x" * 80)
        self.register("b", "y" * 80)
        for status in [404, 429, 503]:
            self.deliver = lambda: response(status, {"error": {"status": "NOT_FOUND"}})
            self.push.send("one", "opened")
        self.deliver = lambda: response(404, None)
        self.push.send("one", "opened")
        self.deliver = lambda: (_ for _ in ()).throw(Timeout("private provider details"))
        with self.assertLogs("google_push", level="WARNING") as logs:
            self.push.send("one", "opened")
        self.assertNotIn("private provider details", str(logs.output))
        self.assertEqual(len(self.messages), 10)
        self.assertEqual(len(self.sql("SELECT * FROM google_push")), 2)

    def test_auth_outage_and_permanent_failure(self):
        self.register("a", "x" * 80)
        self.network.side_effect = Timeout()
        self.push.send("one", "opened")
        self.assertEqual(len(self.sql("SELECT * FROM google_push")), 1)
        self.network.side_effect = self.intercept
        self.deliver = unregistered
        self.push.send("one", "opened")
        self.assertEqual(self.sql("SELECT * FROM google_push"), [])

    def test_rotation_during_delivery_and_logout_of_another_device(self):
        self.register("a", "x" * 80)
        self.register("b", "y" * 80)

        def rotate():
            first, other = ("a", "b") if self.messages[0]["token"] == "x" * 80 else ("b", "a")
            self.register(first, "z" * 80)
            self.sql("DELETE FROM sessions WHERE digest=?", digest_of(other))
            return unregistered()

        self.deliver = rotate
        self.push.send("one", "opened")
        self.assertEqual(len(self.messages), 1)
        self.assertEqual(self.sql("SELECT token FROM google_push"), [("z" * 80,)])
