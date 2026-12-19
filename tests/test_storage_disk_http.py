import http.client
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
os.environ["RDPWC_NO_INIT"] = "1"
import RDPWebConsole as wc  # noqa: E402
from mobile_pairing import READ_PATHS  # noqa: E402


class DiskHttpTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.saved = {name: getattr(wc, name) for name in ("BIND", "TOKEN", "EXEC_ENABLED", "DOWNLOADS_ENABLED",
                                                          "AUDIT_FILE", "USAGE_FILE", "_disk_usage_cache")}
        cls.saved_token = os.environ.get("RDPWC_TOKEN")
        os.environ["RDPWC_TOKEN"] = "disk-unit-token"
        cls.temp = tempfile.TemporaryDirectory()
        wc.AUDIT_FILE = str(Path(cls.temp.name) / "audit.jsonl")
        wc.USAGE_FILE = str(Path(cls.temp.name) / "usage.jsonl")
        wc.BIND, wc.TOKEN = "127.0.0.1", "disk-unit-token"
        wc.EXEC_ENABLED = wc.DOWNLOADS_ENABLED = False
        wc._sessions.clear()
        cls.server = wc.LimitedThreadingHTTPServer(("127.0.0.1", 0), wc.Handler)
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()
        cls.thread.join(timeout=5)
        wc._sessions.clear()
        for name, value in cls.saved.items():
            setattr(wc, name, value)
        if cls.saved_token is None:
            os.environ.pop("RDPWC_TOKEN", None)
        else:
            os.environ["RDPWC_TOKEN"] = cls.saved_token
        cls.temp.cleanup()

    def request(self, path, cookie=None, headers=None):
        connection = http.client.HTTPConnection(*self.server.server_address, timeout=5)
        try:
            h = dict(headers or {})
            if cookie is not None:
                h["Cookie"] = cookie
            connection.request("GET", path, headers=h)
            response = connection.getresponse()
            body = response.read()
            return response.status, dict(response.getheaders()), json.loads(body or b"{}")
        finally:
            connection.close()

    def post(self, path, body):
        connection = http.client.HTTPConnection(*self.server.server_address, timeout=5)
        try:
            connection.request("POST", path, json.dumps(body), {"Content-Type": "application/json"})
            response = connection.getresponse()
            data = response.read()
            return response.status, dict(response.getheaders()), json.loads(data or b"{}")
        finally:
            connection.close()

    def login(self):
        status, headers, data = self.post("/api/login", {"token": "disk-unit-token"})
        self.assertEqual(status, 200)
        return headers["Set-Cookie"].split(";", 1)[0], data["csrf"]

    def test_disk_endpoints_require_a_session(self):
        self.assertEqual(self.request("/api/disk/usage?path=")[0], 401)
        self.assertEqual(self.request("/api/disk/processes")[0], 401)

    def test_stats_carries_measured_disk_io_and_the_threshold_policy(self):
        cookie, _ = self.login()
        snapshot = {"ts": 1_700_000_000.0, "hostname": "host", "cpu": {"pct": 3.0},
                    "ram": {"pct": 4.0, "total": 10, "used": 4},
                    "disks": [{"dev": "C:\\", "mount": "C:\\", "fstype": "NTFS",
                               "total": 100, "used": 40, "free": 60, "pct": 40.0}],
                    "disk_io": {"status": "measured", "read_bps": 1000.0, "write_bps": 2000.0,
                                "read_iops": 10.0, "write_iops": 20.0, "latency_ms": 0.5,
                                "devices": [], "detail": None}}
        with mock.patch.object(wc, "LIVE", snapshot), \
                mock.patch.object(wc, "NETWORK_HISTORY", mock.Mock(snapshot=mock.Mock(return_value={"status": "unavailable"}))), \
                mock.patch.object(wc, "disk_threshold_policy", return_value={"threshold_pct": 93.0, "source": "configured"}):
            status, _, stats = self.request("/api/stats", cookie)
        self.assertEqual(status, 200)
        self.assertEqual(stats["disk_io"]["write_bps"], 2000.0)
        self.assertEqual(stats["disk_policy"], {"threshold_pct": 93.0, "source": "configured"})

    def test_usage_reports_scan_errors_as_client_errors(self):
        cookie, _ = self.login()
        payload = {"path": "C:\\", "readable": True, "children": [], "total_bytes": 0}
        with mock.patch.object(wc, "disk_usage_report", return_value=payload):
            status, _, body = self.request("/api/disk/usage?path=C%3A%5C", cookie)
        self.assertEqual((status, body["readable"]), (200, True))
        with mock.patch.object(wc, "disk_usage_report", side_effect=wc.DiskUsageError("outside the volumes")):
            status, _, body = self.request("/api/disk/usage?path=C%3A%5CWindows", cookie)
        self.assertEqual(status, 400)
        self.assertIn("outside", body["error"])

    def test_processes_report_unavailability_instead_of_an_empty_success(self):
        cookie, _ = self.login()
        with mock.patch.object(wc, "disk_process_working_dirs", return_value={"status": "ok", "items": []}):
            status, _, body = self.request("/api/disk/processes", cookie)
        self.assertEqual((status, body["status"]), (200, "ok"))
        with mock.patch.object(wc, "disk_process_working_dirs", side_effect=RuntimeError("Process working directories are unavailable.")):
            status, _, body = self.request("/api/disk/processes", cookie)
        self.assertEqual(status, 503)
        self.assertIn("unavailable", body["error"])

    def test_monitoring_scope_can_read_the_disk_documents(self):
        self.assertIn("/api/disk/usage", READ_PATHS)
        self.assertIn("/api/disk/processes", READ_PATHS)


if __name__ == "__main__":
    unittest.main()
