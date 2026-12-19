"""Synthetic clocks, local settings and psutil responses only."""
from io import BytesIO
import json
from pathlib import Path
import stat
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

import app_watch as watch


APP = dict(id="worker", label="Worker 1", type="app", name="PrivateWorker.exe")
SERVICE = dict(id="queue", label="Queue", type="service", name="PrivateQueue")
ROW = dict(id="worker", label="Worker 1", type="app", status="running", uptime_s=15,
           cpu=None, memory_mb=128, exits=0, growth=False, over_budget=False)
NOW = 1_800_000_000


class WireTest(unittest.TestCase):
    def test_detached_and_bounded(self):
        self.assertIsNone(watch.validate(None, NOW))
        items = [dict(ROW, id="a" * 31 + str(i), label="界" * 32, cpu=99.99,
                      memory_mb=2**30, uptime_s=NOW, exits=120) for i in range(8)]
        raw = dict(at=NOW, items=items)
        result = watch.validate(raw, NOW)
        self.assertEqual(raw, result)
        self.assertLessEqual(len(json.dumps(result, separators=(",", ":")).encode()), 3500)
        result["items"][0]["id"] = "changed"
        self.assertNotEqual(raw, result)

    def test_malformed_snapshot(self):
        raw = dict(at=NOW, items=[ROW])
        for value in (False, [], {}, dict(raw, command="no"), dict(raw, at=True),
                      dict(raw, at=NOW+1), dict(raw, at=0), dict(raw, at=NOW-0.1), dict(raw, at=NOW-91),
                      dict(raw, items=[ROW, ROW]), dict(raw, items=None),
                      dict(raw, items=[]), dict(raw, items=[1]), dict(raw, items=[APP]),
                      dict(raw, items=[dict(ROW, id=str(i)) for i in range(9)])):
            with self.subTest(value=value), self.assertRaises(ValueError):
                watch.validate(value, NOW)

    def test_no_local_or_inconsistent_fields(self):
        invalid = dict(id=["", "a" * 33, "a b", "../dir", None, []],
                       label=["", " ", " user", "a/b", "a\\b", "a@b", "a\n", "a" * 33, "\ud800"],
                       type=["process", {}], status=[1, "stopped", "unknown", "paused"],
                       uptime_s=[True, -1, 0.1, NOW+1], cpu=[False, -1, 101, float("nan"), []],
                       memory_mb=[True, -1, 2**31, float("inf")], exits=[-1, False, 1.0, 121],
                       growth=[0, None], over_budget=[1, []], pid=[10], name=["secret.exe"],
                         action=["restart"], downtime_s=[0], budget_checked=[False, None, 1, "true"])
        for field, values in invalid.items():
            for value in values:
                with self.subTest(field=field, value=value), self.assertRaises(ValueError):
                    watch.validate(dict(at=NOW, items=[dict(ROW, **{field: value})]), NOW)
        for flag in ("growth", "over_budget", "budget_checked"):
            with self.assertRaises(ValueError):
                watch.validate(dict(at=NOW, items=[dict(ROW, memory_mb=None, **{flag: True})]), NOW)

    def test_optional_stopped_interval_and_wire_age(self):
        stopped = dict(ROW, status="stopped", uptime_s=None, memory_mb=None)
        for row in (stopped, dict(stopped, downtime_s=30)):
            raw = dict(at=NOW-90, items=[row])
            self.assertEqual(watch.validate(raw, NOW), raw)
        for bad in (None, True, 1.5, -1, NOW+1):
            with self.assertRaises(ValueError):
                watch.validate(dict(at=NOW, items=[dict(stopped, downtime_s=bad)]), NOW)


class Missing(Exception):
    pass


def process(pid=10, name="privateworker.EXE", start=NOW-15, mb=128):
    proc = Mock(pid=pid)
    proc.name.return_value = name
    proc.create_time.return_value = start
    proc.is_running.return_value = True
    proc.memory_info.return_value = SimpleNamespace(rss=mb * 2**20)
    proc.cpu_times.return_value = SimpleNamespace(user=1, system=2)
    return proc


class ReaderTest(unittest.TestCase):
    def setUp(self):
        self.tick = 0
        self.raw = b""
        self.settings(APP)
        self.enterContext(patch.object(watch, "_history", {}))
        self.enterContext(patch.object(watch, "_cache", None))
        clock = self.clock = self.enterContext(patch.object(watch, "time"))
        clock.monotonic.side_effect = lambda: self.tick
        clock.time.side_effect = lambda: NOW + self.tick
        self.info = SimpleNamespace(st_mode=stat.S_IFREG, st_size=100, st_nlink=1, st_file_attributes=0)
        self.lstat = self.enterContext(patch.object(Path, "lstat", return_value=self.info))
        self.open = self.enterContext(patch.object(Path, "open", side_effect=lambda mode: BytesIO(self.raw)))
        self.proc = process()
        self.procs = {10: self.proc}
        self.api = Mock(Error=Missing, NoSuchProcess=Missing)
        self.api.pids.side_effect = lambda: list(self.procs)
        self.api.Process.side_effect = lambda pid: self.procs[pid]
        self.api.cpu_count.return_value = 2
        self.service = self.api.win_service_get.return_value
        self.service.status.return_value = "running"
        self.service.pid.return_value = 10
        self.provider = self.enterContext(patch.object(watch, "_provider", return_value=self.api))

    def settings(self, *items, enabled=True):
        self.raw = json.dumps(dict(enabled=enabled, items=items)).encode()

    def item(self, seconds=30):
        self.tick += seconds
        return watch.read()["items"][0]

    def test_disabled_or_malformed_never_scans(self):
        for raw in (b"", b"{", b"[]", b"\xff", b"[" * 2000, b" " * 16385,
                    self.raw.replace(b'"enabled":', b'"enabled":false,"enabled":'),
                    self.raw.replace(b'"items":', b'"run":true,"items":')):
            self.raw = raw
            self.tick += 30
            self.assertIsNone(watch.read())
        for enabled in (False, 1, None):
            self.settings(APP, enabled=enabled)
            self.tick += 30
            self.assertIsNone(watch.read())
        for target in (dict(APP, name=r"C:\private.exe"), dict(APP, name="worker"),
                       dict(APP, name="a.exe & private.exe"), dict(APP, command="no"),
                       dict(APP, cpu_pct=True), dict(APP, cpu_pct=101), dict(APP, memory_mb=0),
                       dict(APP, memory_mb=float("nan")), dict(APP, memory_mb=None)):
            self.settings(target)
            self.tick += 30
            self.assertIsNone(watch.read())
        self.settings(APP, APP)
        self.tick += 30
        self.assertIsNone(watch.read())
        self.settings(APP, dict(APP, id="alias", name=APP["name"].lower()))
        self.tick += 30
        self.assertIsNone(watch.read())
        self.provider.assert_not_called()

    def test_unavailable_settings_and_reparse_points(self):
        self.info.st_file_attributes = stat.FILE_ATTRIBUTE_REPARSE_POINT
        self.assertIsNone(watch.read())
        self.info.st_file_attributes = 0
        self.info.st_nlink = 2
        self.tick += 30
        self.assertIsNone(watch.read())
        self.info.st_nlink = 1
        self.info.st_size = 16385
        self.tick += 30
        self.assertIsNone(watch.read())
        self.lstat.side_effect = PermissionError
        self.tick += 30
        self.assertIsNone(watch.read())
        self.open.assert_not_called()
        self.provider.assert_not_called()

    def test_cache_isolation_and_privacy(self):
        self.settings(APP, SERVICE, dict(APP, id="other", name="Other.exe"))
        snap = watch.read()
        self.assertEqual(snap["at"], NOW)
        self.assertEqual(snap["items"][0], ROW)
        self.assertEqual(snap["items"][1]["uptime_s"], 15)
        self.assertEqual(snap["items"][2]["status"], "stopped")
        self.assertNotIn("private", json.dumps(snap).lower())
        snap["items"][0].clear()
        self.assertEqual(self.item(29), ROW)
        self.open.assert_called_once_with("rb")
        self.api.pids.assert_called_once_with()
        self.api.win_service_get.assert_called_once_with(SERVICE["name"])
        self.assertEqual(self.item(1)["cpu"], 0)
        self.assertEqual(self.api.pids.call_count, 2)

    def test_single_metric_budget_without_other_counter(self):
        self.settings(dict(APP, memory_mb=256))
        self.proc.cpu_times.side_effect = Missing
        self.assertTrue(self.item(0).get("budget_checked"))
        self.settings(dict(APP, memory_mb=256, cpu_pct=30))
        self.assertNotIn("budget_checked", self.item())
        self.settings(dict(APP, cpu_pct=30))
        self.proc.cpu_times.side_effect = None
        self.proc.memory_info.side_effect = PermissionError
        self.assertNotIn("budget_checked", self.item())
        self.assertTrue(self.item().get("budget_checked"))

    def test_process_group_and_budgets(self):
        self.settings(dict(APP, memory_mb=256, cpu_pct=30))
        self.procs[11] = process(11, start=NOW-40)
        self.assertEqual(self.item(0), dict(ROW, memory_mb=256, uptime_s=40))
        self.proc.cpu_times.return_value.user += 12
        self.procs[11].cpu_times.return_value.system += 9
        self.assertEqual(self.item(), dict(ROW, memory_mb=256, uptime_s=70, cpu=35, over_budget=True))
        self.proc.memory_info.return_value.rss += 2**20
        self.assertEqual(self.item(), dict(ROW, memory_mb=257, uptime_s=100, cpu=0, over_budget=True))
        del self.procs[11]
        self.assertEqual(self.item(), dict(ROW, memory_mb=129, uptime_s=105))

    def test_interruptions_reuse_expiry_and_gaps(self):
        self.item(0)
        self.procs[10] = process(start=NOW+1)
        self.assertEqual(self.item(), dict(ROW, uptime_s=29, exits=1))
        self.procs.clear()
        stopped = dict(ROW, status="stopped", uptime_s=None, memory_mb=None, exits=2, downtime_s=0)
        self.assertEqual(self.item(), stopped)
        self.assertEqual(self.item(), dict(stopped, downtime_s=30))
        self.procs[10] = process(start=NOW+110)
        self.assertEqual(self.item()["exits"], 2)
        self.procs.clear()
        self.assertEqual(self.item(91), stopped)
        self.assertEqual(self.item(3600)["exits"], 0)

    def test_incomplete_scan_is_unknown_and_breaks_continuity(self):
        self.item(0)
        self.proc.name.side_effect = PermissionError
        unknown = dict(ROW, status="unknown", uptime_s=None, memory_mb=None)
        self.assertEqual(self.item(), unknown)
        self.api.pids.side_effect = OSError
        self.assertEqual(self.item(), unknown)
        self.api.pids.side_effect = None
        self.api.pids.return_value = []
        self.assertEqual(self.item(), dict(unknown, status="stopped", downtime_s=0))
        self.api.pids.return_value = [10, 11]
        self.procs[11] = process(11)
        self.assertEqual(self.item(), dict(unknown, status="running"))

    def test_downtime_requires_continuous_stopped_samples(self):
        self.settings(SERVICE)
        self.service.status.return_value = "stopped"
        self.assertEqual(self.item(0)["downtime_s"], 0)
        self.assertEqual(self.item(30)["downtime_s"], 30)
        self.assertEqual(self.item(60)["downtime_s"], 90)
        self.assertEqual(self.item(91)["downtime_s"], 0)
        self.service.status.return_value = "paused"
        self.assertNotIn("downtime_s", self.item())
        self.service.status.return_value = "stopped"
        self.assertEqual(self.item()["downtime_s"], 0)

    def test_stale_slow_or_failed_sample_disables_local_recovery(self):
        first = watch.read()
        targets = watch.local_targets(first)
        self.assertEqual(targets, [APP])
        targets.clear()
        self.assertEqual(watch.local_targets(first), [APP])
        self.tick = 61
        self.assertIsNone(watch.local_targets(first))
        self.clock.time.side_effect = [NOW+61, NOW+122]
        self.assertIsNone(watch.read())
        self.assertIsNone(watch.local_targets(first))
        self.tick = 122
        self.clock.time.side_effect = lambda: NOW+self.tick
        self.provider.side_effect = ImportError
        self.assertIsNone(watch.read())
        self.assertFalse(watch._history)

    def test_metrics_fail_independently(self):
        self.item(0)
        self.proc.memory_info.side_effect = PermissionError
        self.assertEqual(self.item(), dict(ROW, uptime_s=45, memory_mb=None, cpu=0))
        self.proc.memory_info.side_effect = None
        self.proc.cpu_times.side_effect = Missing
        self.assertEqual(self.item(), dict(ROW, uptime_s=75))
        self.proc.cpu_times.side_effect = None
        self.assertIsNone(self.item()["cpu"])
        self.api.cpu_count.return_value = None
        self.assertIsNone(self.item()["cpu"])
        self.proc.is_running.return_value = False
        self.assertEqual(self.item(), dict(ROW, uptime_s=None, memory_mb=None))

    def test_service_only_no_enumeration_or_inferred_stop(self):
        self.settings(SERVICE)
        self.assertEqual(self.item(0)["status"], "running")
        self.service.pid.side_effect = PermissionError
        self.assertEqual(self.item(), dict(ROW, id="queue", type="service", label="Queue",
                                           uptime_s=None, memory_mb=None))
        self.service.status.return_value = "stopped"
        self.assertEqual(self.item()["exits"], 1)
        for state in ("paused", "start_pending", None):
            self.service.status.return_value = state
            self.assertEqual(self.item()["status"], "unknown")
        self.api.win_service_get.side_effect = Missing
        self.assertEqual(self.item()["status"], "unknown")
        self.api.pids.assert_not_called()

    def test_sustained_growth_reset_and_no_spike(self):
        def grow(increment):
            self.proc.memory_info.return_value.rss += increment * 2**20
            return self.item()["growth"]

        self.item(0)
        for _ in range(9):
            self.assertFalse(grow(8))
        self.assertTrue(grow(8))
        self.assertFalse(grow(-1))
        self.assertFalse(grow(256))
        for _ in range(10):
            self.assertFalse(grow(0))
        self.assertFalse(self.item(91)["growth"])
        for _ in range(9):
            self.assertFalse(grow(20))
        self.proc.create_time.return_value = NOW + self.tick
        self.assertFalse(grow(20))
        self.assertEqual(self.item()["exits"], 1)

    def test_reconfiguration_and_disable_clear_history(self):
        self.item(0)
        self.proc.create_time.return_value = NOW+1
        self.assertEqual(self.item()["exits"], 1)
        self.settings(dict(APP, name="Other.exe"))
        self.assertEqual(self.item()["exits"], 0)
        self.settings(APP, enabled=False)
        self.tick += 30
        self.assertIsNone(watch.read())
        self.assertEqual(watch._history, {})
        self.settings(APP)
        self.assertIsNone(self.item()["cpu"])


if __name__ == "__main__":
    unittest.main()
