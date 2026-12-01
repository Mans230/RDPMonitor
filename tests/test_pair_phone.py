"""Bridge launcher diagnostics: private HTTPS readiness and code-pairing capability."""
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import pair_phone


class PairPhoneBridgeTests(unittest.TestCase):
    """bridge_status() is the only supported way to check this bridge; it must
    never make an HTTP request without an exact private HTTPS origin."""

    def setUp(self):
        directory = self.enterContext(tempfile.TemporaryDirectory())
        self.state = Path(directory) / "state.json"
        self.origin = "https://pair-test.tail.ts.net"
        self.settings = {"auth_mode": "passkey", "bind": "127.0.0.1",
                         "trusted_proxy_origin": self.origin, "passkey_origin": self.origin,
                         "mobile_pairing_enabled": True}

    def write(self, **overrides):
        self.state.write_text(json.dumps(self.settings | overrides), encoding="utf-8")

    def health(self, payload, status=200):
        self.write()
        reply = io.BytesIO(json.dumps(payload).encode())
        reply.status = status
        with mock.patch.object(pair_phone.urllib.request, "build_opener") as build:
            build.return_value.open.return_value = reply
            return pair_phone.bridge_status(self.state)

    def test_panel_without_code_pairing_is_reported_as_needing_the_update(self):
        """The production panel advertises mobile_pairing but no mobile_code_pairing."""
        url, message = self.health({"ok": True, "auth": "passkey", "mobile_pairing": True})
        self.assertIsNone(url)
        self.assertIn("short-code pairing", message)
        with mock.patch.object(pair_phone, "bridge_status", return_value=(url, message)), \
                mock.patch.object(pair_phone.webbrowser, "open") as opener:
            self.assertEqual(pair_phone.main([]), 1)
            opener.assert_not_called()

    def test_panel_with_code_pairing_is_reported_ready_and_opens_the_owner_page(self):
        url, message = self.health({"ok": True, "auth": "passkey",
                                    "mobile_pairing": True, "mobile_code_pairing": True})
        self.assertEqual(url, self.origin + "/")
        self.assertIn("code pairing are ready", message)
        with mock.patch.object(pair_phone, "bridge_status", return_value=(url, message)), \
                mock.patch.object(pair_phone.webbrowser, "open", return_value=True) as opener:
            self.assertEqual(pair_phone.main([]), 0)
            opener.assert_called_once_with(self.origin + "/mobile/pair-phone")

    def test_disabled_pairing_names_the_enable_command_and_makes_no_request(self):
        self.write(mobile_pairing_enabled=False)
        with mock.patch.object(pair_phone.urllib.request, "build_opener") as build:
            url, message = pair_phone.bridge_status(self.state)
            build.assert_not_called()
        self.assertIsNone(url)
        self.assertIn("Enable mobile pairing on the server", message)
        self.assertIn(f"private-enable {self.origin} --mobile-pairing", message)
        self.assertNotIn("webconsole_state.json", message)

    def test_missing_or_unhealthy_health_payloads_never_report_ready(self):
        for payload in ({"ok": False, "auth": "passkey", "mobile_pairing": True},
                        {"ok": True, "auth": "token", "mobile_pairing": True},
                        {"ok": True, "auth": "passkey"}):
            with self.subTest(payload=payload):
                url, _message = self.health(payload)
                self.assertIsNone(url)

    def test_the_launcher_never_opens_a_browser_for_an_unready_bridge(self):
        self.write(mobile_pairing_enabled=False)
        with mock.patch.object(pair_phone, "bridge_status", return_value=(None, "not ready")), \
                mock.patch.object(pair_phone.webbrowser, "open") as opener:
            self.assertEqual(pair_phone.main(["--check"]), 1)
            self.assertEqual(pair_phone.main([]), 1)
            opener.assert_not_called()


if __name__ == "__main__":
    unittest.main()
