import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock


ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "webconsole"))
os.environ["RDPWC_NO_INIT"] = "1"
import RDPWebConsole as wc  # noqa: E402


def counters(read_bytes=0, write_bytes=0, read_count=0, write_count=0, read_time=0, write_time=0):
    return {"read_bytes": read_bytes, "write_bytes": write_bytes, "read_count": read_count,
            "write_count": write_count, "read_time": read_time, "write_time": write_time}


class DiskRateTests(unittest.TestCase):
    def test_measured_rates_iops_and_average_service_time(self):
        row = wc.disk_rate_row(counters(2000, 4000, 20, 40, 10, 30), counters(), 2.0)
        self.assertEqual(row["read_bps"], 1000.0)
        self.assertEqual(row["write_bps"], 2000.0)
        self.assertEqual(row["read_iops"], 10.0)
        self.assertEqual(row["write_iops"], 20.0)
        self.assertEqual(row["latency_ms"], round(40 / 60, 3))

    def test_measured_zero_is_kept_and_zero_operations_have_no_latency(self):
        row = wc.disk_rate_row(counters(10, 20, 3, 4, 5, 6), counters(10, 20, 3, 4, 5, 6), 2.0)
        self.assertEqual((row["read_bps"], row["write_bps"]), (0.0, 0.0))
        self.assertEqual((row["read_iops"], row["write_iops"]), (0.0, 0.0))
        self.assertIsNone(row["latency_ms"])

    def test_missing_operation_counters_stay_unavailable_instead_of_zero(self):
        row = wc.disk_rate_row({"read_bytes": 10, "write_bytes": 20}, {"read_bytes": 0, "write_bytes": 0}, 1.0)
        self.assertEqual(row["read_bps"], 10.0)
        self.assertIsNone(row["read_iops"])
        self.assertIsNone(row["write_iops"])
        self.assertIsNone(row["latency_ms"])

    def test_reset_or_backwards_counters_skip_the_sample(self):
        self.assertIsNone(wc.disk_rate_row(counters(1, 2), counters(9, 2), 1.0))
        self.assertIsNone(wc.disk_rate_row(counters(1, 2), counters(0, 2), 0.0))
        self.assertIsNone(wc.disk_rate_row(counters(None, 2), counters(0, 2), 1.0))
        self.assertIsNone(wc.disk_rate_row(counters(True, 2), counters(0, 2), 1.0))


class DiskPolicyTests(unittest.TestCase):
    def setUp(self):
        wc._disk_policy_cache.update(at=0.0, value=None)
        self.config = {}

    def tearDown(self):
        wc._disk_policy_cache.update(at=0.0, value=None)

    def test_configured_threshold_is_used_verbatim(self):
        self.config["disk_threshold"] = 93
        with mock.patch.object(wc, "rdpm_config", return_value=self.config):
            self.assertEqual(wc.disk_threshold_policy(), {"threshold_pct": 93.0, "source": "configured"})

    def test_missing_or_malformed_threshold_falls_back_to_documented_default(self):
        for value in (None, "90", 0, 100, float("nan")):
            wc._disk_policy_cache.update(at=0.0, value=None)
            if value is None:
                self.config = {}
            else:
                self.config = {"disk_threshold": value}
            with mock.patch.object(wc, "rdpm_config", return_value=self.config):
                self.assertEqual(wc.disk_threshold_policy(), {"threshold_pct": 90.0, "source": "monitor-default"})

    def test_threshold_is_cached_between_polls(self):
        self.config["disk_threshold"] = 70
        with mock.patch.object(wc, "rdpm_config", return_value=self.config) as load:
            self.assertEqual(wc.disk_threshold_policy()["threshold_pct"], 70.0)
            self.config["disk_threshold"] = 80
            self.assertEqual(wc.disk_threshold_policy()["threshold_pct"], 70.0)
        self.assertEqual(load.call_count, 1)


class DiskUsageTests(unittest.TestCase):
    def setUp(self):
        wc._disk_usage_cache.clear()
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name) / "volume"
        self.root.mkdir()
        (self.root / "big" / "nested").mkdir(parents=True)
        (self.root / "big" / "a.bin").write_bytes(b"x" * 1000)
        (self.root / "big" / "nested" / "b.bin").write_bytes(b"y" * 500)
        (self.root / "small.txt").write_bytes(b"z" * 100)
        (self.root / "empty").mkdir()
        self.live = {"disks": [{"mount": str(self.root), "device": "test", "fstype": "test",
                                "total": 10_000, "used": 1_000, "free": 9_000, "pct": 10.0}]}
        self.saved_live = dict(wc.LIVE)
        wc.LIVE.clear()
        wc.LIVE.update(self.live)
        self.saved_depth = wc.DISK_USAGE_MAX_DEPTH

    def tearDown(self):
        wc.LIVE.clear()
        wc.LIVE.update(self.saved_live)
        wc._disk_usage_cache.clear()
        wc.DISK_USAGE_MAX_DEPTH = self.saved_depth
        self.temp.cleanup()

    def report(self, path=None):
        return wc.disk_usage_report(str(path or self.root))

    def test_children_are_measured_and_sorted_with_exact_total(self):
        report = self.report()
        self.assertTrue(report["readable"])
        self.assertTrue(report["complete"])
        self.assertFalse(report["truncated"])
        self.assertEqual(report["total_bytes"], 1600)
        self.assertEqual([row["name"] for row in report["children"]], ["big", "small.txt", "empty"])
        big = report["children"][0]
        self.assertEqual((big["kind"], big["size_bytes"], big["complete"]), ("dir", 1500, True))
        self.assertEqual(report["children"][1]["kind"], "file")
        self.assertEqual(report["children"][1]["size_bytes"], 100)
        self.assertEqual(report["children"][2]["size_bytes"], 0)

    def test_depth_limit_marks_sizes_partial_instead_of_claiming_them_exact(self):
        deep = self.root / "a" / "b" / "c" / "d" / "e"
        deep.mkdir(parents=True)
        (deep / "hidden.bin").write_bytes(b"q" * 4000)
        wc.DISK_USAGE_MAX_DEPTH = 2
        report = self.report()
        self.assertTrue(report["depth_limited"])
        self.assertFalse(report["complete"])
        deep_row = next(row for row in report["children"] if row["name"] == "a")
        self.assertFalse(deep_row["complete"])
        self.assertLess(deep_row["size_bytes"], 4000)
        self.assertEqual(report["total_bytes"], sum(row["size_bytes"] or 0 for row in report["children"]))

    def test_access_denied_child_is_reported_not_sized_as_zero(self):
        denied = self.root / "locked"
        denied.mkdir()
        real_scan = wc._scan_folder

        def scan(path, budget, depth):
            if os.path.basename(path) == "locked":
                return 0, False, 1
            return real_scan(path, budget, depth)

        with mock.patch.object(wc, "_scan_folder", side_effect=scan):
            report = self.report()
        row = next(row for row in report["children"] if row["name"] == "locked")
        self.assertFalse(row["complete"])
        self.assertEqual(row["denied"], 1)
        self.assertEqual(report["denied"], 1)
        self.assertFalse(report["complete"])

    def test_unreadable_root_is_not_reported_as_empty(self):
        real_scandir = os.scandir

        def guarded(path):
            if os.path.realpath(os.path.abspath(path)) == os.path.realpath(os.path.abspath(self.root)):
                raise PermissionError("denied for test")
            return real_scandir(path)

        with mock.patch.object(wc.os, "scandir", side_effect=guarded):
            report = self.report()
        self.assertFalse(report["readable"])
        self.assertIsNone(report["total_bytes"])
        self.assertEqual(report["children"], [])

    def test_paths_outside_the_monitored_volumes_and_relative_paths_are_rejected(self):
        with self.assertRaises(wc.DiskUsageError):
            wc.disk_usage_report("relative/path")
        with self.assertRaises(wc.DiskUsageError):
            wc.disk_usage_report(str(Path(self.temp.name).parent))
        with self.assertRaises(wc.DiskUsageError):
            wc.disk_usage_report(str(self.root / "missing"))
        with self.assertRaises(wc.DiskUsageError):
            wc.disk_usage_report("")

    def test_repeat_requests_inside_the_cache_window_do_not_rescan(self):
        first = self.report()
        (self.root / "small.txt").write_bytes(b"z" * 5000)
        second = self.report()
        self.assertIs(second, first)
        self.assertEqual(second["total_bytes"], 1600)
        wc._disk_usage_cache.clear()
        self.assertEqual(self.report()["total_bytes"], 6500)


class FakeProcess:
    def __init__(self, pid, name, rss=1024, directory=None, error=None):
        self.pid = pid
        self._name = name
        self._rss = rss
        self._directory = directory
        self._error = error
        self.info = {"pid": pid, "name": name, "username": "user",
                     "memory_info": mock.Mock(rss=rss)}

    def cwd(self):
        if self._error is not None:
            raise self._error
        return self._directory


class DiskProcessTests(unittest.TestCase):
    def setUp(self):
        wc._disk_process_cache.update(at=0.0, payload=None)
        self.saved_limit = wc.DISK_PROCESS_SCAN_LIMIT
        self.saved_rows = wc.DISK_PROCESS_ROWS

    def tearDown(self):
        wc._disk_process_cache.update(at=0.0, payload=None)
        wc.DISK_PROCESS_SCAN_LIMIT = self.saved_limit
        wc.DISK_PROCESS_ROWS = self.saved_rows

    def run_with(self, processes):
        with mock.patch.object(wc.psutil, "process_iter", return_value=processes):
            return wc.disk_process_working_dirs()

    def test_obtainable_denied_and_unknown_working_directories_are_distinguished(self):
        processes = [
            FakeProcess(10, "explorer.exe", 300, directory="C:\\Users\\maro"),
            FakeProcess(20, "trusted.exe", 200, error=wc.psutil.AccessDenied(20)),
            FakeProcess(30, "gone.exe", 100, error=wc.psutil.NoSuchProcess(30)),
        ]
        payload = self.run_with(processes)
        rows = {row["pid"]: row for row in payload["items"]}
        self.assertEqual(rows[10]["cwd"], "C:\\Users\\maro")
        self.assertEqual(rows[10]["cwd_status"], "ok")
        self.assertIsNone(rows[20]["cwd"])
        self.assertEqual(rows[20]["cwd_status"], "denied")
        self.assertIsNone(rows[30]["cwd"])
        self.assertEqual(rows[30]["cwd_status"], "unknown")
        self.assertEqual((payload["scanned"], payload["denied"], payload["unknown"]), (3, 1, 1))
        self.assertEqual(payload["status"], "partial")

    def test_scan_and_display_caps_are_honest(self):
        wc.DISK_PROCESS_SCAN_LIMIT = 2
        wc.DISK_PROCESS_ROWS = 1
        processes = [FakeProcess(pid, "p%d.exe" % pid, 100 - pid, directory="C:\\w") for pid in (1, 2, 3)]
        payload = self.run_with(processes)
        self.assertEqual(payload["scanned"], 3)
        self.assertEqual(payload["attempted"], 2)
        self.assertEqual(len(payload["items"]), 1)
        self.assertTrue(payload["truncated"])
        self.assertEqual(payload["status"], "partial")

    def test_empty_process_list_is_reported_as_ok_empty_not_unavailable(self):
        payload = self.run_with([])
        self.assertEqual(payload["items"], [])
        self.assertEqual(payload["status"], "ok")

    def test_process_iter_failure_is_reported_as_unavailable(self):
        with mock.patch.object(wc.psutil, "process_iter", side_effect=RuntimeError("no access")):
            with self.assertRaises(RuntimeError):
                wc.disk_process_working_dirs()
