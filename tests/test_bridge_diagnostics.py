import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock
import urllib.error

import pair_phone
import rdp_suite


class BridgeDiagnosticsTests(unittest.TestCase):
    def setUp(self):
        directory = self.enterContext(tempfile.TemporaryDirectory())
        self.root = Path(directory)
        self.state = self.root / "state.json"
        self.origin = "https://example.tail.ts.net"
        self.settings = {"auth_mode": "passkey", "bind": "127.0.0.1",
                         "trusted_proxy_origin": self.origin, "passkey_origin": self.origin,
                         "mobile_pairing_enabled": True}

    def write(self, data):
        self.state.write_text(json.dumps(data), encoding="utf-8")

    def test_bad_configuration_does_not_make_an_http_request(self):
        self.write(self.settings | {"passkey_origin": "https://wrong.tail.ts.net"})
        with mock.patch.object(pair_phone.urllib.request, "build_opener") as build:
            self.assertIsNone(pair_phone.bridge_status(self.state)[0])
            self.write(self.settings | {"mobile_pairing_enabled": False})
            self.assertIn("Enable mobile pairing", pair_phone.bridge_status(self.state)[1])
            build.assert_not_called()

    def test_live_health_uses_only_the_private_origin_and_reports_disabled_pairing(self):
        self.write(self.settings)
        health = {"ok": True, "auth": "passkey", "mobile_pairing_supported": True, "mobile_pairing": False}
        reply = io.BytesIO(json.dumps(health).encode())
        reply.status = 200
        with mock.patch.object(pair_phone, "_serve_port_hint", return_value=None), \
                mock.patch.object(pair_phone.urllib.request, "build_opener") as build:
            opener = build.return_value
            opener.open.return_value = reply
            message = pair_phone.bridge_status(self.state)[1]
            self.assertIn("Enable mobile pairing on the server", message)
            self.assertNotIn("Update", message)
            opener.open.assert_called_once_with(self.origin + "/health", timeout=5)
            healthy = io.BytesIO(json.dumps(health | {"mobile_pairing": True, "mobile_code_pairing": True}).encode())
            healthy.status = 200
            opener.open.return_value = healthy
            self.assertEqual(pair_phone.bridge_status(self.state)[0], self.origin + "/")
            opener.open.side_effect = urllib.error.HTTPError(self.origin, 302, "", {}, None)
            self.assertIn("HTTP 302", pair_phone.bridge_status(self.state)[1])

    @unittest.skipUnless(pair_phone.os.name == "nt", "Windows Serve check")
    def test_serve_hint_identifies_the_matching_host_and_port(self):
        web = {"example.tail.ts.net:9443": {"Handlers": {"/": {"Proxy": "http://127.0.0.1:8399"}}},
               "another.tail.ts.net:443": {"Handlers": {"/": {"Proxy": "http://127.0.0.1:8399"}}}}
        with mock.patch.object(pair_phone.subprocess, "run") as run:
            run.return_value.stdout = json.dumps({"Web": web}).encode()
            self.assertIn("9443", pair_phone._serve_port_hint(self.origin))
            web["example.tail.ts.net:443"] = web["example.tail.ts.net:9443"]
            run.return_value.stdout = json.dumps({"Web": web}).encode()
            self.assertIsNone(pair_phone._serve_port_hint(self.origin))

    def test_check_never_launches_browser(self):
        with mock.patch.object(pair_phone, "bridge_status", return_value=(self.origin + "/", "Ready")), \
                mock.patch.object(pair_phone.webbrowser, "open") as opener:
            self.assertEqual(pair_phone.main(["--check"]), 0)
            opener.assert_not_called()

    def test_notification_status_only_includes_counts_and_pending_age(self):
        (self.root / "alert_queue.json").write_text(json.dumps([
            [99992, "private chat", "private alert"], [900, "private chat", "expired alert"]
        ]), encoding="utf-8")
        (self.root / "file_queue.json").write_text("{invalid", encoding="utf-8")
        with mock.patch.object(rdp_suite, "ROOT", str(self.root)):
            result = rdp_suite._notification_backlog(100000)
        self.assertEqual(result, {"alerts": {"pending": 1, "expired": 1, "oldest_pending_seconds": 8},
                                  "files": {"state": "unavailable"}})
