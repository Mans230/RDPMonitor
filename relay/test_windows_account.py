"""Offline Windows publisher recovery and packaging checks. No task, network or host writes."""
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock, call, patch
from urllib.error import HTTPError

import package_account
import windows_account as agent


def rejected(code):
    error = HTTPError("https://fixture.invalid", code, "", {}, None)
    error.close()
    return error


class WindowsPublisherTest(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.path = self.root / "publisher.dat"
        self.pending = self.path.with_suffix(".pending")
        self.ticket = "i" * 43
        self.secret = "s" * 43
        self.calls = []
        self.elapsed = 0
        self.responses = []
        mock = patch.object(agent, "Connection", self.connect)
        mock.start()
        self.addCleanup(mock.stop)

    def connect(self, secret, endpoint):
        self.secret_used = secret
        return type("Fixture", (), {"secret": secret, "post": self.post})()

    def post(self, method, data=None, **options):
        self.calls.append((method, options.get("ticket")))
        if method == "start":
            self.assertEqual(self.pending.read_text(), self.secret_used)
            self.assertEqual(data["ticket"], self.ticket)
        result = self.responses.pop(0)
        if isinstance(result, BaseException):
            raise result
        return result

    def wait(self, seconds):
        self.elapsed += seconds

    def link(self, *responses):
        self.responses = list(responses)
        agent.link({}, self.ticket, self.path, wait=self.wait, report=lambda message: None,
                   clock=lambda: self.elapsed)
        self.assertEqual(self.responses, [])

    def test_lost_start_response_resumes_without_another_start(self):
        with self.assertRaises(OSError):
            self.link(OSError("response lost"))
        secret = self.pending.read_text()
        self.link(dict(pending=True, code="001234", expires_in=30), dict(id="machine"))
        self.assertEqual(self.calls, [("start", None), ("status", self.ticket), ("status", None)])
        self.assertEqual(self.path.read_text(), secret)
        self.assertFalse(self.pending.exists())

    def test_interrupt_after_claim_recovers_key(self):
        with self.assertRaises(KeyboardInterrupt):
            self.link(dict(code="123456", expires_in=60), KeyboardInterrupt())
        secret = self.pending.read_text()
        self.link(dict(id="machine"))
        self.assertEqual(self.path.read_text(), secret)
        self.assertFalse(self.pending.exists())
        self.assertEqual(self.calls[-1], ("status", self.ticket))

    def test_repair_keeps_existing_key_and_checks_owner(self):
        self.path.write_text(self.secret)
        self.link(dict(id="machine"))
        self.assertEqual(self.path.read_text(), self.secret)
        self.assertEqual(self.calls, [("status", self.ticket)])

    def test_ambiguous_status_and_wrong_account_preserve_keys(self):
        for path in (self.pending, self.path):
            path.write_text(self.secret)
            for failure in (OSError("offline"), rejected(400), rejected(409), rejected(503)):
                with self.assertRaises(OSError):
                    self.link(failure)
                self.assertEqual(path.read_text(), self.secret)
            path.unlink()
        self.assertEqual(self.calls, [("status", self.ticket)] * 8)

    def test_unknown_credential_allows_new_pairing(self):
        self.path.write_text(self.secret)
        self.link(rejected(410), dict(code="001234", expires_in=45), dict(id="replacement"))
        self.assertNotEqual(self.path.read_text(), self.secret)
        self.assertEqual(self.calls, [("status", self.ticket), ("start", None), ("status", None)])

    def test_poll_deadline_retains_pending_key_on_timeout(self):
        with self.assertRaises(TimeoutError):
            self.link(dict(code="012345", expires_in=5), OSError(), rejected(503), OSError())
        self.assertEqual(self.elapsed, 5)
        self.assertTrue(self.pending.exists())
        self.assertFalse(self.path.exists())

    def test_rejected_diagnostics_retry_only_the_same_core_reading(self):
        collector = Mock()
        collector.attach.side_effect = lambda data: data.update(diagnostics={"at": 100})
        with patch.object(agent.time, "sleep"), patch.object(agent.psutil, "cpu_percent"), \
                patch.object(agent, "sample", side_effect=lambda previous: ({"ts": 100}, None)):
            for code in (400, 413, 401, 409, 503):
                conn = Mock()
                conn.post.side_effect = [rejected(code), {}]
                expected = [call("publish", {"ts": 100, "diagnostics": {"at": 100}})]
                if code in (400, 413):
                    agent.publish(conn, None, once=True, collector=collector)
                    expected.append(call("publish", {"ts": 100}))
                else:
                    with self.assertRaises(HTTPError):
                        agent.publish(conn, None, once=True, collector=collector)
                self.assertEqual(conn.post.call_args_list, expected)

    def test_readiness_only_after_server_acceptance(self):
        ready = self.root / "publication.ready"
        ready.touch()
        self.responses = [rejected(400), {}]
        with patch.object(agent.time, "sleep"), patch.object(agent.psutil, "cpu_percent"), \
                patch.object(agent, "sample", return_value=({}, None)):
            with self.assertRaises(HTTPError):
                agent.publish(self, ready, once=True)
            self.assertEqual(ready.read_bytes(), b"")
            agent.publish(self, ready, once=True)
            self.assertEqual(ready.read_bytes(), b"OK")

    def test_local_watch_settings_and_recovery_history_never_ship(self):
        target = self.root / "windows.zip"
        target.write_bytes(b"previous")
        for name in ("app-watch.json", "WATCH-RECOVERY.JSON", "watch-recovery.state.json"):
            def invalid_stage(dest):
                (dest / "runtime").mkdir(parents=True)
                (dest / "runtime" / name).write_text("fixture")
            with self.subTest(name=name), patch.object(package_account, "stage", invalid_stage):
                with self.assertRaises(ValueError):
                    package_account.package(target)
                self.assertEqual(target.read_bytes(), b"previous")
                self.assertEqual(list(self.root.iterdir()), [target])

    def test_failed_build_preserves_archive_and_cleans_staging(self):
        target = self.root / "windows.zip"
        target.write_bytes(b"previous")
        def invalid_stage(dest):
            (dest / "runtime").mkdir(parents=True)
            (dest / "runtime" / "publisher.dat").write_text("fixture")

        with patch.object(package_account, "stage", invalid_stage), self.assertRaises(ValueError):
            package_account.package(target)
        self.assertEqual(target.read_bytes(), b"previous")
        self.assertEqual(list(self.root.iterdir()), [target])


if __name__ == "__main__":
    unittest.main()
