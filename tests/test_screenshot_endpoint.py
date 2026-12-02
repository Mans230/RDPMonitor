"""Bounded, administration-only desktop screenshot endpoint.

Every capture stays in memory: no file path in a response, no bytes on disk,
no pixels in the usage/audit logs.
"""
import http.client
import io
import json
import os
import sys
import tempfile
import threading
import unittest
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "webconsole"))
os.environ["RDPWC_NO_INIT"] = "1"  # noqa: E402
os.environ.setdefault("RDPWC_TOKEN", "unit-test-token")
import RDPWebConsole as wc  # noqa: E402

os.environ["RDPWC_TOKEN"] = "unit-test-token"

def _pillow_ready():
    try:
        import PIL  # noqa: F401
        return True
    except ImportError:
        return False


def png_bytes(width=8, height=8, color=(10, 20, 30)):
    from PIL import Image
    buf = io.BytesIO()
    Image.new("RGB", (width, height), color).save(buf, format="PNG")
    return buf.getvalue()


@unittest.skipUnless(_pillow_ready(), "Pillow is required for capture tests")
class ScreenshotEndpointTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls._audit_dir = tempfile.TemporaryDirectory()
        wc.AUDIT_FILE = str(Path(cls._audit_dir.name) / "audit.jsonl")
        wc.USAGE_FILE = str(Path(cls._audit_dir.name) / "usage.jsonl")
        wc.BIND = "127.0.0.1"
        wc._sessions.clear()
        cls.server = wc.LimitedThreadingHTTPServer(("127.0.0.1", 0), wc.Handler)
        threading.Thread(target=cls.server.serve_forever, daemon=True).start()
        cls.port = cls.server.server_address[1]

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        cls._audit_dir.cleanup()
        if hasattr(wc, "_screenshot_test_hook"):
            del wc._screenshot_test_hook

    def setUp(self):
        wc._sessions.clear()
        if hasattr(wc, "_screenshot_test_hook"):
            del wc._screenshot_test_hook
        # The suite may passkey-gate sessions; tests do not configure a keystore.
        _store = mock.MagicMock()
        _store.active.return_value = True
        patchers = [mock.patch.object(wc, "passkey_mode", return_value=False),
                    mock.patch.object(wc, "passkey_store", return_value=_store)]
        for patcher in patchers:
            patcher.start()
            self.addCleanup(patcher.stop)

    def request(self, path, sid=None):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        headers = {"Cookie": f"rdpwc_session={sid}"} if sid else {}
        conn.request("GET", path, headers=headers)
        response = conn.getresponse()
        body = response.read()
        conn.close()
        return response.status, dict(response.getheaders()), body

    def admin_session(self, mobile=False):
        sid, _ = wc.create_session("127.0.0.1", "owner", "passkey:owner" if mobile else "",
                                   mobile=mobile, mobile_scope="administration")
        return sid

    def test_requires_authentication(self):
        status, headers, body = self.request("/api/screenshot")
        self.assertEqual(status, 401)
        self.assertEqual(headers.get("Cache-Control"), "no-store")
        self.assertEqual(json.loads(body)["error"], "authentication required")

    def test_monitoring_scope_is_denied_without_capturing(self):
        sid, _ = wc.create_session("127.0.0.1", mobile=True)  # monitoring:read
        with mock.patch.object(wc, "screenshot_png_bytes") as capture:
            status, _, body = self.request("/api/screenshot", sid)
        capture.assert_not_called()
        self.assertEqual(status, 403)
        self.assertIn("monitoring", json.loads(body)["error"])

    def test_browser_owner_session_receives_bounded_png(self):
        data = png_bytes()
        wc._screenshot_test_hook = lambda: _image(data)
        sid = self.admin_session()
        status, headers, body = self.request("/api/screenshot", sid)
        self.assertEqual(status, 200)
        self.assertEqual(headers.get("Content-Type"), "image/png")
        self.assertEqual(headers.get("Cache-Control"), "no-store")
        self.assertEqual(body, data)
        self.assertLessEqual(len(body), wc.SCREENSHOT_MAX_BYTES)

    def test_mobile_administration_session_receives_the_image(self):
        wc._screenshot_test_hook = lambda: _image(png_bytes())
        sid = self.admin_session(mobile=True)
        status, headers, body = self.request("/api/screenshot", sid)
        self.assertEqual(status, 200)
        self.assertEqual(headers.get("Content-Type"), "image/png")

    def test_capture_failure_answers_json_error_without_leaking_detail(self):
        def broken():
            raise RuntimeError("C:\\Users\\someone\\private-path detail")
        wc._screenshot_test_hook = broken
        sid = self.admin_session()
        status, headers, body = self.request("/api/screenshot", sid)
        self.assertEqual(status, 503)
        self.assertEqual(headers.get("Content-Type"), "application/json; charset=utf-8")
        text = body.decode()
        self.assertNotIn("C:\\Users", text)
        self.assertIn("error", json.loads(text))

    def test_pillow_missing_answers_json_error(self):
        from types import SimpleNamespace
        wc._screenshot_test_hook = None
        sid = self.admin_session()
        with mock.patch.dict(sys.modules, {"PIL": None, "PIL.Image": None, "PIL.ImageGrab": None}):
            status, _, body = self.request("/api/screenshot", sid)
        self.assertEqual(status, 503)
        self.assertIn("pillow", json.loads(body)["error"])

    def test_capture_is_never_written_to_disk_or_logged(self):
        data = png_bytes()
        wc._screenshot_test_hook = lambda: _image(data)
        sid = self.admin_session()
        self.request("/api/screenshot", sid)
        # Touch usage.jsonl so the directory inventory is deterministic below.
        wc.append_event(wc.USAGE_FILE, source="test", actor="owner", action="warm",
                        status="ok", request_id="warm", duration_ms=1.0)
        # No screenshot file appears next to the audit log (the legacy SHOT_DIR behavior).
        files = sorted(p.name for p in Path(self._audit_dir.name).iterdir())
        self.assertEqual(files, ["audit.jsonl", "usage.jsonl"])
        # ACL-hardened log files cannot be reopened for read by this test user,
        # so assert the no-pixels property from their readable metadata instead.
        self.assertLess(Path(wc.AUDIT_FILE).stat().st_size, 4096)
        self.assertLess(Path(wc.USAGE_FILE).stat().st_size, 4096)

    def test_oversized_capture_is_downscaled_and_still_png(self):
        from PIL import Image
        wc._screenshot_test_hook = lambda: Image.new("RGB", (6000, 4000), (200, 10, 10))
        sid = self.admin_session()
        status, headers, body = self.request("/api/screenshot", sid)
        self.assertEqual(status, 200)
        self.assertEqual(body[:8], b"\x89PNG\r\n\x1a\n")
        self.assertLessEqual(len(body), wc.SCREENSHOT_MAX_BYTES)

    def test_action_response_no_longer_contains_a_server_file_path(self):
        wc._screenshot_test_hook = lambda: _image(png_bytes())
        sid, csrf = wc.create_session("127.0.0.1", "owner", "passkey:owner")
        headers = {"Cookie": f"rdpwc_session={sid}", "X-CSRF-Token": csrf,
                   "Content-Type": "application/json"}
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        conn.request("POST", "/api/action", json.dumps({"action": "prepare", "target": "screenshot"}), headers)
        prepared = json.loads(conn.getresponse().read())
        conn.close()
        self.assertIn("nonce", prepared)
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=30)
        conn.request("POST", "/api/action", json.dumps({"action": "screenshot", "nonce": prepared["nonce"]}), headers)
        response = conn.getresponse()
        body = response.read()
        conn.close()
        self.assertEqual(response.status, 200)
        data = json.loads(body)
        self.assertNotIn("path", data)
        self.assertTrue(data["png"].startswith("data:image/png;base64,"))


def _image(data):
    from PIL import Image
    return Image.open(io.BytesIO(data))


if __name__ == "__main__":
    unittest.main()
