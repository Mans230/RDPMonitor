from contextlib import closing, contextmanager
import http.client
import json
import os
from pathlib import Path
import sqlite3
import sys
import tempfile
import threading
import time
import unittest
from types import SimpleNamespace
from unittest import mock
from urllib.parse import urlencode

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "webconsole"))
os.environ["RDPWC_NO_INIT"] = "1"
import RDPWebConsole as wc


class AppHistoryTests(unittest.TestCase):
    def setUp(self):
        runtime = ROOT / "test-runtime"
        runtime.mkdir(exist_ok=True)
        directory = tempfile.TemporaryDirectory(dir=runtime)
        self.addCleanup(directory.cleanup)
        self.path = Path(directory.name) / "apps.sqlite3"

    def test_a_database_with_no_schema_is_an_empty_history_not_an_error(self):
        from app_history import AppHistory

        history = AppHistory(self.path)
        open(self.path, "wb").close()  # left behind by an interrupted first write
        self.assertEqual(history.points("worker.exe", now=12003), [])
        self.path.unlink()
        sqlite3.connect(self.path).close()  # connected to but never recorded to
        self.assertEqual(history.points("worker.exe", now=12003), [])
        self.path.write_bytes(b"fixture database error")
        with self.assertRaises(sqlite3.DatabaseError):
            history.points("worker.exe", now=12003)

    def test_records_current_minutes_only_and_leaves_gaps(self):
        from app_history import AppHistory

        history = AppHistory(self.path)
        app = {"app": "worker.exe", "cpu": 25.0, "ram": 9000}
        self.assertEqual(history.points("worker.exe", now=12003), [])
        self.assertFalse(self.path.exists())
        history.record([app], 4, sampled_at=12001, now=12003)
        AppHistory(self.path).record([dict(app, cpu=90)], 4, sampled_at=12004, now=12005)
        history.record([app], 4, sampled_at=12059, now=12061)
        history.record([app], 4, sampled_at=12062, now=12079)
        history.record([], 4, sampled_at=12121, now=12122)
        history.record([dict(app, cpu=0, ram=12345)], 4, sampled_at=12181, now=12182)
        self.assertEqual(history.points("worker.exe", now=12182), [
            {"t": 12000, "cpu": 6.25, "ram": 9000},
            {"t": 12180, "cpu": 0.0, "ram": 12345},
        ])
        self.assertEqual(history.points("Worker.exe", now=12182), [])

    def test_caps_buckets_and_advertised_apps_and_prunes_expired_rows(self):
        from app_history import AppHistory

        history = AppHistory(self.path)
        start = 86400
        app = {"app": "app0.exe", "cpu": 4.0, "ram": 100}
        for t in range(start, start + 1440 * 60, 60):
            history.record([app], 4, sampled_at=t, now=t)
        end = start + 1440 * 60
        apps = [dict(app, app=f"app{i}.exe", path="private path", user="private user") for i in range(61)]
        history.record(apps, 4, sampled_at=end, now=end)
        points = history.points("app0.exe", now=end)
        self.assertEqual(len(points), 1440)
        self.assertEqual((points[0]["t"], points[-1]["t"]), (start + 60, end))
        self.assertEqual(history.points("app59.exe", now=end), [{"t": end, "cpu": 1.0, "ram": 100}])
        self.assertEqual(history.points("app60.exe", now=end), [])
        self.assertEqual(history.points("app0.exe", now=end + 86400), [])
        with closing(sqlite3.connect(self.path)) as db:
            self.assertEqual(db.execute("SELECT MIN(t) FROM app_points").fetchone()[0], start + 60)
        self.assertNotIn(b"private", self.path.read_bytes())

    def test_history_route_uses_live_stats_auth_and_exact_decoded_name(self):
        with mock.patch.object(wc, "STATE", {}), mock.patch.object(wc, "BIND", "127.0.0.1"):
            with running_console() as server:
                def request(query, sid=None):
                    conn = http.client.HTTPConnection(*server.server_address, timeout=5)
                    try:
                        headers = {"Cookie": f"rdpwc_session={sid}"} if sid else {}
                        conn.request("GET", "/api/apps/history" + query, headers=headers)
                        response = conn.getresponse()
                        return response.status, json.loads(response.read())
                    finally:
                        conn.close()

                app = "éditeur+' & tools.exe"
                query = "?" + urlencode({"app": app})
                self.assertEqual(request(query)[0], 401)
                self.assertFalse(self.path.exists())
                from app_history import AppHistory

                history = AppHistory(self.path)
                now = time.time()
                history.record([{"app": app, "cpu": 25, "ram": 2048}], 4, sampled_at=now, now=now)
                with mock.patch.object(wc, "APP_HISTORY", history), mock.patch.object(wc, "_sessions", {}):
                    for mobile, scope in ((False, "monitoring:read"), (True, "monitoring:read"),
                                          (True, "administration")):
                        sid, _ = wc.create_session("127.0.0.1", mobile=mobile, mobile_scope=scope)
                        self.assertEqual(request(query, sid), (200, {
                            "points": [{"t": int(now) // 60 * 60, "cpu": 6.25, "ram": 2048}]
                        }))
                    for invalid in ("", "?app=", "?app=a&app=b", "?app=a&other=b", "?app=%00",
                                    "?app=%FF", "?app=%2", "?app=x%2Fy", "?app=" + "a" * 256):
                        with self.subTest(query=invalid):
                            self.assertEqual(request(invalid, sid), (400, {"error": "Invalid app name."}))
                    self.assertEqual(request("?app=missing.exe", sid), (200, {"points": []}))
                    self.path.write_bytes(b"fixture database error")
                    self.assertEqual(request(query, sid), (503, {"error": "App history unavailable."}))

    def test_icon_route_only_uses_advertised_candidates_for_authenticated_monitoring(self):
        live = {"apps": [{"app": "worker.exe", "pids": [123, 456]}]}
        with mock.patch.multiple(wc, STATE={}, BIND="127.0.0.1", LIVE=live, _sessions={}), \
                mock.patch.object(wc, "get_icon", side_effect=lambda app, pids: "fixture" if pids else None) as get_icon, \
                running_console() as server:
            sid, _ = wc.create_session("127.0.0.1", mobile=True)
            with closing(http.client.HTTPConnection(*server.server_address, timeout=5)) as conn:
                def request(query, authenticated=True):
                    headers = {"Cookie": f"rdpwc_session={sid}"} if authenticated else {}
                    conn.request("GET", "/api/apps/icon?" + query, headers=headers)
                    response = conn.getresponse()
                    return response.status, json.loads(response.read())

                self.assertEqual(request("app=worker.exe", False)[0], 401)
                self.assertEqual(request("app=worker.exe&pid=1")[0], 400)
                get_icon.assert_not_called()
                self.assertEqual(request("app=worker.exe"), (200, {"icon": "fixture"}))
                get_icon.assert_called_once_with("worker.exe", [123, 456])
                self.assertEqual(request("app=missing.exe"), (200, {"icon": None}))
                get_icon.assert_called_with("missing.exe", ())

    def test_sampler_uses_complete_measurements_and_isolates_database_failure(self):
        from app_history import AppHistory

        history = AppHistory(self.path)
        before = {"t": None, "net_t": None, "net": {}, "disk": {}, "cpu_times": None}
        proc = SimpleNamespace(pid=1234, info={"name": "Worker.exe", "create_time": 10,
                               "cpu_times": SimpleNamespace(user=1.0, system=0.0),
                               "memory_info": SimpleNamespace(rss=2000)})
        with mock.patch.multiple(wc, APP_HISTORY=history, LIVE={}, _prev=before, proc_cpu_prev={}, LAST_ERR=None), \
                mock.patch.object(wc, "rdp_sessions", return_value=[]), \
                mock.patch.object(wc, "get_rdp_ips", return_value=[]), \
                mock.patch.object(wc.psutil, "process_iter", return_value=[proc]), \
                mock.patch.object(wc.psutil, "cpu_count", return_value=4), \
                mock.patch.object(wc.time, "time") as clock:
            clock.return_value = 12001
            wc.sample_once()
            self.assertEqual(history.points("worker.exe", now=12001), [])
            proc.info["cpu_times"].user = 1.5
            clock.return_value = 12003
            wc.sample_once()
            self.assertEqual(history.points("worker.exe", now=12003), [
                {"t": 12000, "cpu": 6.25, "ram": 2000}
            ])

            clock.return_value = 12062
            wc.sample_once()
            self.assertEqual(len(history.points("worker.exe", now=12062)), 1)
            proc.info["create_time"] = 20
            clock.return_value = 12064
            wc.sample_once()
            self.assertEqual(len(history.points("worker.exe", now=12064)), 1)

            clock.return_value = 12122
            wc.sample_once()
            clock.return_value = 12124
            self.path.write_bytes(b"fixture database error")
            wc.sample_once()
            self.assertEqual(wc.LIVE["ts"], 12124)
            self.assertEqual(wc.LIVE["apps"][0]["app"], "worker.exe")
            self.assertIsNone(wc.LAST_ERR)


    def test_history_route_answers_an_unwritten_database_with_no_points(self):
        from app_history import AppHistory

        history = AppHistory(self.path)
        sqlite3.connect(self.path).close()  # connected to but never recorded to
        with mock.patch.multiple(wc, STATE={}, BIND="127.0.0.1", APP_HISTORY=history, _sessions={}):
            with running_console() as server:
                def request(sid=None):
                    conn = http.client.HTTPConnection(*server.server_address, timeout=5)
                    try:
                        headers = {"Cookie": f"rdpwc_session={sid}"} if sid else {}
                        conn.request("GET", "/api/apps/history?app=worker.exe", headers=headers)
                        response = conn.getresponse()
                        return response.status, json.loads(response.read())
                    finally:
                        conn.close()

                self.assertEqual(request()[0], 401)
                sid, _ = wc.create_session("127.0.0.1", mobile=True)
                self.assertEqual(request(sid), (200, {"points": []}))


@contextmanager
def running_console():
    with wc.LimitedThreadingHTTPServer(("127.0.0.1", 0), wc.Handler) as server:
        thread = threading.Thread(target=server.serve_forever)
        thread.start()
        try:
            yield server
        finally:
            server.shutdown()
            thread.join()
