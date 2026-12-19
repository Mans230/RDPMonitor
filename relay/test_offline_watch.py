"""Synthetic clocks, temporary databases, in-process WSGI and fake HTTPS only."""
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import secrets
import sqlite3
import tempfile
import unittest
from unittest.mock import patch

from werkzeug.test import Client

import offline_watch


class WatchTest(unittest.TestCase):
    def setUp(self):
        root = next((p for p in Path(__file__).resolve().parents if p.name == "test-runtime"), None)
        tmp = tempfile.TemporaryDirectory(dir=root)
        self.addCleanup(tmp.cleanup)
        self.database = Path(tmp.name) / "watch.db"
        self.now = 1800000000
        self.a, self.b, self.admin, self.hook = [secrets.token_urlsafe(32) for _ in range(4)]
        self.config = dict(database=str(self.database), status_token=self.admin,
                           webhook_url="https://channel.invalid/send?k=" + self.hook,
                           hosts={"alpha": dict(token=self.a, grace_s=120, first_grace_s=300),
                                  "beta": dict(token=self.b)})
        self.events = []
        transport = patch("offline_watch.HTTPSConnection")
        self.https = transport.start()
        self.addCleanup(transport.stop)
        self.restart()

    def send(self, body):
        self.events.append(json.loads(body))
        return True

    def restart(self):
        self.watch = offline_watch.Watch(self.config, lambda: self.now, self.send)
        self.client = Client(self.watch)

    def pulse(self, token):
        response = self.client.post("/pulse/" + token, data=b"")
        self.assertEqual(response.status_code, 204)
        self.assertEqual(response.data, b"")

    def status(self):
        response = self.client.get("/status", headers={"Authorization": "Bearer " + self.admin})
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.headers["Cache-Control"], "no-store")
        return response.json["hosts"]

    def drain(self):
        for _ in range(10):
            if not self.watch.deliver_one():
                return
        self.fail("Delivery queue did not drain")

    def test_exact_empty_post_and_separate_read_only_bearer(self):
        path = "/pulse/" + self.a
        for url in ["/", path + "/", path + "?q=1", "/pulse/" + self.admin,
                    path[:-1], "//bad.invalid" + path, "/%70ulse/" + self.a]:
            response = self.client.post(url)
            self.assertEqual(response.status_code, 404)
            self.assertEqual(response.data, b"")
        self.assertEqual(self.client.post(path, data=b"1").status_code, 404)
        self.assertEqual(self.client.get(path).status_code, 404)
        for auth in ["", "Bearer " + self.a, "Basic " + self.admin]:
            response = self.client.get("/status", headers={"Authorization": auth})
            self.assertEqual(response.status_code, 404)
            self.assertEqual(response.data, b"")
        self.assertEqual(self.client.post("/status", headers={
            "Authorization": "Bearer " + self.admin}).status_code, 404)
        self.now += 301
        self.assertEqual(self.status()["alpha"]["state"], "waiting")
        self.assertFalse(self.watch.deliver_one())  # GET cannot trigger evaluation.
        self.watch.tick()
        self.assertEqual(self.status()["alpha"]["state"], "unconfirmed")

    def test_waiting_deadline_survives_restart_and_late_first_is_distinct(self):
        start = self.now
        self.now += 299
        self.restart()
        row = self.status()["alpha"]
        self.assertEqual(row["duration_s"], 299)
        self.assertIsNone(row["uptime_s"])
        self.assertIsNone(row["last_contact"])
        self.now += 1
        self.watch.tick()
        self.restart()
        self.drain()
        self.assertEqual(self.status()["beta"]["state"], "waiting")
        self.now += 17
        self.pulse(self.a)
        self.pulse(self.a)
        self.restart()
        self.drain()
        self.assertEqual([(e["kind"], e["at"], e["duration_s"]) for e in self.events],
                         [("missing_first", start + 300, 300), ("first_contact", self.now, 17)])
        self.assertIsNone(self.status()["alpha"]["last_outage_s"])

    def test_stalled_evaluator_does_not_report_continued_uptime(self):
        self.pulse(self.a)
        self.now += 16
        self.assertTrue(self.watch.status()["evaluation_stale"])
        self.assertIsNone(self.status()["alpha"]["uptime_s"])
        self.watch.tick()
        self.assertFalse(self.watch.status()["evaluation_stale"])
        self.assertEqual(self.status()["alpha"]["uptime_s"], 16)

    def test_per_host_grace_outage_recovery_and_uptime(self):
        start = self.now
        self.pulse(self.a)
        self.pulse(self.b)
        self.now += 30
        self.pulse(self.a)
        self.now += 119
        self.restart()
        self.assertEqual(self.status()["alpha"]["uptime_s"], 149)
        self.assertFalse(self.watch.deliver_one())
        self.now += 1
        self.watch.tick()
        self.watch.tick()
        self.assertEqual(self.status()["beta"]["state"], "online")
        self.restart()
        self.drain()
        self.now += 29
        row = self.status()["alpha"]
        self.assertEqual((row["state"], row["duration_s"], row["last_contact"]),
                         ("offline", 29, start + 30))
        self.assertIsNone(row["uptime_s"])
        self.pulse(self.a)
        self.restart()
        self.pulse(self.a)
        self.now += 1
        self.watch.tick()
        self.drain()
        self.restart()
        self.drain()
        self.assertEqual([(e["host"], e["kind"], e["duration_s"]) for e in self.events],
                         [("alpha", "outage", 150), ("alpha", "recovery", 29), ("beta", "outage", 180)])
        self.assertEqual(self.events[1]["last_contact"], start + 30)
        self.assertEqual(self.status()["alpha"]["last_outage_s"], 29)
        self.assertEqual(self.status()["alpha"]["uptime_s"], 1)

    def test_late_pulse_before_sweep_and_concurrent_ticks(self):
        self.pulse(self.a)
        self.now += 127
        self.pulse(self.a)
        self.now += 121
        with ThreadPoolExecutor(max_workers=4) as pool:
            list(pool.map(lambda i: self.watch.tick() if i % 2 else self.watch.pulse("alpha"), range(8)))
        self.drain()
        self.assertEqual([(e["kind"], e["duration_s"]) for e in self.events],
                         [("outage", 120), ("recovery", 7), ("outage", 120), ("recovery", 1)])
        self.assertEqual(len({e["id"] for e in self.events}), 4)

    def test_failed_delivery_durable_ordered_and_does_not_block_another_host(self):
        self.pulse(self.a)
        self.pulse(self.b)
        self.now += 181
        self.watch.tick()
        attempts = []

        def fail(body):
            attempts.append(json.loads(body))
            raise TimeoutError(self.hook)

        self.watch.send = fail
        self.assertTrue(self.watch.deliver_one())
        self.pulse(self.a)
        self.restart()
        self.drain()
        self.assertEqual([e["host"] for e in self.events], ["beta"])
        row = self.status()["alpha"]
        self.assertEqual((row["pending"], row["failures"], row["next_attempt_at"]),
                         (2, 1, self.now + 15))
        self.now += 15
        self.watch.send = lambda body: False
        self.assertTrue(self.watch.deliver_one())
        self.assertEqual(self.status()["alpha"]["next_attempt_at"], self.now + 30)
        self.now += 30
        self.restart()
        self.drain()
        self.assertEqual(self.events[1], attempts[0])
        self.assertEqual(self.events[2]["kind"], "recovery")
        self.assertEqual(self.events[2]["duration_s"], 61)
        row = self.status()["alpha"]
        self.assertEqual((row["pending"], row["delivered_at"]), (0, self.now))
        self.restart()
        self.assertFalse(self.watch.deliver_one())
        for secret in (self.a, self.b, self.admin, self.hook):
            self.assertNotIn(secret, json.dumps([self.status(), self.events]))
            self.assertNotIn(secret.encode(), self.database.read_bytes())

    def test_transaction_rolls_back_on_queue_failure(self):
        self.pulse(self.a)
        self.now += 121
        with patch.object(self.watch, "enqueue", side_effect=sqlite3.OperationalError(self.a)):
            response = self.client.post("/pulse/" + self.a)
            self.assertEqual(response.status_code, 503)
            self.assertEqual(response.data, b"")
        self.restart()
        self.assertEqual(self.status()["alpha"]["state"], "offline")
        self.pulse(self.a)
        self.drain()
        self.assertEqual([e["kind"] for e in self.events], ["outage", "recovery"])

    def test_rotation_and_removed_host(self):
        self.pulse(self.a)
        self.now += 121
        self.watch.tick()
        alpha = self.config["hosts"].pop("alpha")
        self.restart()
        self.assertEqual(set(self.status()), {"beta"})
        self.assertFalse(self.watch.deliver_one())
        alpha["token"] = secrets.token_urlsafe(32)
        self.config["hosts"]["alpha"] = alpha
        self.restart()
        self.assertEqual(self.client.post("/pulse/" + self.a).status_code, 404)
        self.pulse(alpha["token"])
        self.drain()
        self.assertEqual([e["kind"] for e in self.events], ["outage", "recovery"])

    def test_webhook_https_post_no_redirect_and_idempotency(self):
        post = offline_watch.webhook(self.config["webhook_url"])
        conn = self.https.return_value
        response = conn.getresponse.return_value.__enter__.return_value
        body = json.dumps({"id": "test", "kind": "outage"})
        for code, result in [(302, False), (500, False), (204, True)]:
            response.status = code
            self.assertEqual(post(body), result)
            self.https.assert_called_once_with("channel.invalid", None, timeout=5)
            conn.request.assert_called_once_with("POST", "/send?k=" + self.hook, body.encode(),
                                                 {"Content-Type": "application/json", "Idempotency-Key": "test"})
            conn.close.assert_called_once()
            self.https.reset_mock()

    def test_invalid_configuration(self):
        for url in ["http://channel.invalid", "https:///send", "https://x@y.invalid",
                    "https://channel.invalid:0", "https://channel.invalid/#x", "https://x.invalid/\n"]:
            with self.assertRaises(ValueError):
                offline_watch.Watch(dict(self.config, webhook_url=url))
        for overrides in [dict(hosts={}), dict(port=0), dict(bind="0.0.0.0"), dict(database="relative.db"),
                          dict(status_token=self.a), dict(status_token="a" * 43), dict(status_token="short")]:
            with self.assertRaises(ValueError):
                offline_watch.Watch(dict(self.config, **overrides))
        for settings in [dict(token=self.b), dict(grace_s=89), dict(first_grace_s=True),
                         dict(grace_s=86401), dict(token="bad/path")]:
            hosts = dict(self.config["hosts"])
            hosts["alpha"] = dict(hosts["alpha"], **settings)
            with self.assertRaises(ValueError):
                offline_watch.Watch(dict(self.config, hosts=hosts))

    def test_cli_loopback_only_without_starting_listener_or_workers(self):
        path = self.database.with_name("synthetic.json")
        path.write_text(json.dumps(self.config), encoding="utf-8")
        with patch("waitress.create_server") as server, patch("offline_watch.Thread") as thread:
            offline_watch.main(path)
            self.assertEqual(server.call_args.kwargs["host"], "127.0.0.1")
            self.assertEqual(server.call_args.kwargs["max_request_body_size"], 1)
            self.assertEqual(thread.call_count, 2)
            self.https.assert_not_called()
        path.write_text('{"hosts": {}, "hosts": {}}', encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "Duplicate"):
            offline_watch.main(path)


if __name__ == "__main__":
    unittest.main()
