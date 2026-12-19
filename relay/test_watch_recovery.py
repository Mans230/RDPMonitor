"""Synthetic files and clocks, with the entire Windows API boundary replaced."""
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Event
import unittest
from unittest.mock import call, patch
from copy import deepcopy

import app_watch
import watch_recovery as recovery


NOW = 1_800_000_000


def item(key="worker", kind="service", status="stopped"):
    return dict(id=key, type=kind, label="Shared label", status=status, uptime_s=None,
                cpu=None, memory_mb=None, exits=1, growth=False, over_budget=False)


class WireTests(unittest.TestCase):
    def test_detached_bounded_history(self):
        value = {"history": [dict(id="w" * 32, at=253402300799, result="notice_failed") for _ in range(8)]}
        copy = recovery.validate(value, 253402300799)
        self.assertLessEqual(len(json.dumps(copy).encode()), 1200)
        value["history"][0]["id"] = "changed"
        self.assertEqual(copy["history"][0]["id"], "w" * 32)
        self.assertIsNone(recovery.validate(None, NOW))

    def test_no_directives_private_text_or_invalid_evidence(self):
        row = dict(id="worker", at=NOW, result="requested")
        for value in ([], False, {}, {"history": [], "enabled": True}, {"history": None},
                      {"history": [row] * 9}, {"history": [dict(row, at=NOW-1), row]}):
            with self.subTest(value=value), self.assertRaises(ValueError):
                recovery.validate(value, NOW)
        for changes in (dict(id="x.command"), dict(id="x"*33), dict(id=[]), dict(at=True),
                        dict(at=0), dict(at=NOW+1), dict(at=1.5), dict(result="running"),
                        dict(result=[]), dict(result="start"), dict(service="private")):
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                recovery.validate({"history": [dict(row, **changes)]}, NOW)


class RecoveryTests(unittest.TestCase):
    def setUp(self):
        self.api = self.enterContext(patch.object(recovery, "_windows")).return_value
        self.api.OpenSCManagerW.return_value = 10
        self.api.OpenServiceW.return_value = 20
        self.api.QueryServiceStatus.side_effect = self.status
        self.api.StartServiceW.return_value = 1
        self.api.RegisterEventSourceW.return_value = 30
        self.api.ReportEventW.return_value = 1
        self.enterContext(patch.dict(recovery.os.environ, {"RDPMONITOR_WATCH_RECOVERY": "1"}))
        self.clock = self.enterContext(patch.object(recovery, "time"))
        self.clock.time.return_value = NOW
        self.clock.monotonic.return_value = 10
        self.enterContext(patch.object(app_watch, "time", self.clock))
        self.enterContext(patch.object(app_watch, "_cache", None))
        self.enterContext(patch.object(app_watch, "_history", {}))
        self.provider = self.enterContext(patch.object(app_watch, "_provider", side_effect=AssertionError))
        advanced = Path(__file__).absolute().parents[2]
        fixtures = advanced / "fixtures" if advanced.parts[-2:] == ("test-runtime", "advanced") else None
        tmp = self.enterContext(TemporaryDirectory(dir=fixtures))
        root = Path(tmp)
        for module in (recovery, app_watch):
            self.enterContext(patch.object(module, "_ROOT", root))
        self.policy = root / "watch-recovery.json"
        self.state = root / "watch-recovery.state.json"
        self.watch = root / "app-watch.json"
        self.settings = dict(enabled=True, services={"worker": "PrivateService"}, notify_apps=["desktop"],
                             attempts_per_day=2, cooldown_s=300)
        self.policy.write_text(json.dumps(self.settings), encoding="utf-8")
        self.state.write_text('{"attempts":{},"history":[]}', encoding="utf-8")
        self.watch.write_text(json.dumps(dict(enabled=True, items=[
            dict(id="worker", label="Worker", type="service", name="PrivateService"),
            dict(id="desktop", label="Editor", type="app", name="PrivateEditor.exe")
        ])), encoding="utf-8")
        for name in ("_worker", "_last_sample", "_cache"):
            self.enterContext(patch.object(recovery, name, None))
        self.addCleanup(self.finish)

    def finish(self):
        if recovery._worker:
            recovery._worker.join(3)
            self.assertFalse(recovery._worker.is_alive())

    @staticmethod
    def status(handle, status):
        status[0], status[1] = 0x10, 1
        return True

    def enable(self):
        # Also enables synthetic tests on non-Windows runners.
        self.enterContext(patch.object(recovery, "_enabled", return_value=True))

    def sample(self, *items, at=NOW):
        self.clock.time.return_value = at
        snapshot = dict(at=at, items=list(items) or [item()])
        app_watch._cache = self.clock.monotonic(), deepcopy(snapshot), app_watch._settings()
        return snapshot

    def read(self, *items, at=NOW):
        recovery.read(self.sample(*items, at=at))
        self.finish()
        return recovery._cache

    def test_off_without_exact_opt_in(self):
        for flag in ("", "true", "yes", "0"):
            with patch.dict(recovery.os.environ, {"RDPMONITOR_WATCH_RECOVERY": flag}):
                self.assertIsNone(self.read())
                self.assertIsNone(recovery._worker)
        self.assertEqual(self.api.mock_calls, [])

    def test_invalid_or_unlisted_readings(self):
        self.enable()
        for snapshot in (None, {}, dict(at=NOW-61, items=[item()]), dict(at=NOW+1, items=[item()]),
                         dict(at=NOW, items=[item(), item()]), dict(at=NOW, items=[dict(item(), command="x")]),
                         dict(at=NOW, items=[item()], recovery={"history": []})):
            self.assertIsNone(recovery.read(snapshot))
            self.assertIsNone(recovery._worker)
        self.read(item(status="unknown"), item("desktop", "app", "running"), item("other"))
        self.read(item("desktop"), item("worker", "app"), at=NOW+1)
        self.assertEqual(self.api.mock_calls, [])

    def test_only_the_latest_local_sample_can_trigger_recovery(self):
        self.enable()
        self.assertIsNone(recovery.read(dict(at=NOW, items=[item()])))
        forged = self.sample(item(status="running"))
        forged["items"][0]["status"] = "stopped"
        self.assertIsNone(recovery.read(forged))
        sample = self.sample()
        self.clock.monotonic.return_value += 61
        self.assertIsNone(recovery.read(sample))
        sample = self.sample()
        self.clock.time.return_value += 61
        self.assertIsNone(recovery.read(sample))
        self.assertIsNone(recovery._worker)
        self.assertEqual(self.api.mock_calls, [])

    def test_retargeted_settings_cannot_reuse_stopped_sample(self):
        self.enable()
        snapshot = self.sample()
        for path in (self.watch, self.policy):
            path.write_text(path.read_text().replace("PrivateService", "Replacement"), encoding="utf-8")
        recovery.read(snapshot)
        self.finish()
        self.assertIsNone(recovery._cache)
        self.assertEqual(self.api.mock_calls, [])

    def test_real_sampler_contract_with_mocked_service(self):
        self.enable()
        self.provider.side_effect = None
        api = self.provider.return_value
        api.Error = api.NoSuchProcess = OSError
        api.cpu_count.return_value = 2
        api.pids.return_value = []
        api.win_service_get.return_value.status.return_value = "stopped"
        snapshot = app_watch.read()
        self.assertEqual(snapshot["items"][0]["downtime_s"], 0)
        recovery.read(snapshot)
        self.finish()
        self.api.StartServiceW.assert_called_once_with(20, 0, None)
        self.api.ReportEventW.assert_called_once()
        self.assertNotIn("Private", json.dumps(recovery.read(snapshot)))

    def test_invalid_policies_and_wrong_service_fail_closed(self):
        self.enable()
        for index, changes in enumerate((
                dict(enabled=1), dict(enabled=False), dict(command="any"), dict(services={"worker": "Other"}),
                dict(services={"worker": "PrivateService;start"}), dict(services={"worker": r"C:\test.exe"}),
                dict(services={"worker": "PrivateService", "other": "privateservice"}),
                dict(cooldown_s=True), dict(cooldown_s=299), dict(attempts_per_day=4),
                dict(attempts_per_day=True), dict(notify_apps=["worker"]), dict(notify_apps=[[]]))):
            with self.subTest(changes=changes):
                self.policy.write_text(json.dumps(dict(self.settings, **changes)), encoding="utf-8")
                self.assertIsNone(self.read(at=NOW+index))
        for index, text in enumerate(("", " " * 16385, '{"enabled":true,"enabled":false}')):
            self.policy.write_text(text, encoding="utf-8")
            self.assertIsNone(self.read(at=NOW+20+index))
        self.policy.unlink()
        self.assertIsNone(self.read(at=NOW+30))
        self.assertEqual(self.api.mock_calls, [])

    def test_state_is_required_locked_valid_and_durable_before_start(self):
        self.enable()
        for index, data in enumerate(("", "{}", '{"attempts":{},"history":false}',
                                      '{"attempts":{"privateservice":[1800000100]},"history":[]}',
                                      '{"attempts":{"privateservice":[1799999998,1799999999]},"history":[]}')):
            self.state.write_text(data, encoding="utf-8")
            self.assertIsNone(self.read(at=NOW-10+index))
        self.state.unlink()
        self.assertIsNone(self.read(at=NOW+1))
        self.state.write_text('{"attempts":{},"history":[]}', encoding="utf-8")
        with self.state.open("r+b") as locked:
            recovery._lock_file(locked)
            self.assertIsNone(self.read(at=NOW+2))
        with patch.object(recovery.os, "fsync", side_effect=OSError):
            self.assertIsNone(self.read(at=NOW+3))
        self.assertEqual(self.api.mock_calls, [])

    def test_exact_local_service_no_args_and_persistent_rolling_limit(self):
        self.enable()
        result = self.read()
        self.assertEqual(result, {"history": [dict(id="worker", at=NOW, result="requested")]})
        self.assertNotIn("PrivateService", json.dumps(result))
        self.api.OpenSCManagerW.assert_called_once_with(None, None, 1)
        self.api.OpenServiceW.assert_called_once_with(10, "PrivateService", 0x14)
        self.api.StartServiceW.assert_called_once_with(20, 0, None)
        self.assertEqual(self.api.CloseServiceHandle.call_args_list, [call(20), call(10)])
        recovery._cache = recovery._worker = recovery._last_sample = None
        self.read(at=NOW+299)
        self.api.StartServiceW.assert_called_once()
        self.api.StartServiceW.return_value = 0
        second = self.read(at=NOW+300)
        self.assertEqual(second["history"][0]["result"], "failed")
        self.read(item(status="running"), at=NOW+301)
        self.read(at=NOW+86399)
        self.assertEqual(self.api.StartServiceW.call_count, 2)
        self.read(at=NOW+86400)
        self.assertEqual(self.api.StartServiceW.call_count, 3)

    def test_interrupted_outcome_keeps_reservation(self):
        self.enable()
        save = recovery._save
        def fail_outcome(stream, state):
            if state["history"][0]["result"] != "reserved":
                raise OSError("private")
            save(stream, state)
        with patch.object(recovery, "_save", side_effect=fail_outcome):
            self.assertIsNone(self.read())
        self.assertEqual(self.read(at=NOW+1)["history"][0]["result"], "reserved")
        self.api.StartServiceW.assert_called_once()

    def test_only_confirmed_stopped_win32_service(self):
        self.enable()
        for i, (kind, state) in enumerate(((1, 1), (0x10, 2), (0x20, 4), (0x20, 7), (0x10, 0))):
            def status(handle, values):
                values[0], values[1] = kind, state
                return True
            self.api.QueryServiceStatus.side_effect = status
            result = self.read(at=NOW+i*86400)
            self.assertEqual(result["history"][0]["result"], "skipped")
        self.api.QueryServiceStatus.side_effect = OSError("private")
        self.assertEqual(self.read(at=NOW+5*86400)["history"][0]["result"], "failed")
        self.api.StartServiceW.assert_not_called()

    def test_revocation_during_query_blocks_start(self):
        self.enable()
        def revoke(handle, values):
            self.policy.unlink()
            return self.status(handle, values)
        self.api.QueryServiceStatus.side_effect = revoke
        self.read()
        self.api.StartServiceW.assert_not_called()

    def test_expiry_and_new_observation_during_query_block_start(self):
        self.enable()
        def delayed(handle, values):
            self.clock.time.return_value += 61
            return self.status(handle, values)
        self.api.QueryServiceStatus.side_effect = delayed
        self.assertEqual(self.read()["history"][0]["result"], "skipped")
        def restarted(handle, values):
            self.sample(item(status="running"), at=NOW+301)
            return self.status(handle, values)
        self.api.QueryServiceStatus.side_effect = restarted
        self.assertEqual(self.read(at=NOW+300)["history"][0]["result"], "skipped")
        self.api.StartServiceW.assert_not_called()

    def test_expiry_during_event_registration_blocks_notice(self):
        self.enable()
        def delayed(*args):
            self.clock.monotonic.return_value += 61
            return 30
        self.api.RegisterEventSourceW.side_effect = delayed
        self.assertEqual(self.read(item("desktop", "app"))["history"][0]["result"], "notice_failed")
        self.api.ReportEventW.assert_not_called()
        self.api.DeregisterEventSource.assert_called_once_with(30)

    def test_desktop_is_notification_only_with_bounded_history(self):
        self.enable()
        app = item("desktop", "app")
        first = self.read(app)
        self.assertEqual(first["history"][0]["result"], "manual")
        self.api.RegisterEventSourceW.assert_called_once_with(None, "RDPMonitor")
        self.api.DeregisterEventSource.assert_called_once_with(30)
        self.assertIn("desktop", self.api.ReportEventW.call_args.args[7][0])
        self.read(app, at=NOW+1)
        self.api.ReportEventW.assert_called_once()
        self.api.ReportEventW.return_value = 0
        for day in range(1, 10):
            latest = self.read(app, at=NOW+day*86400)
        self.assertEqual(len(latest["history"]), 8)
        self.assertEqual(latest["history"][0]["result"], "notice_failed")
        self.api.OpenSCManagerW.assert_not_called()

    def test_slow_api_does_not_block_sampler_or_queue_repeated_starts(self):
        self.enable()
        entered, release = Event(), Event()
        def delayed(*args):
            entered.set()
            return release.wait(3)
        self.api.StartServiceW.side_effect = delayed
        snapshot = self.sample()
        try:
            self.assertIsNone(recovery.read(snapshot))
            self.assertTrue(entered.wait(2))
            worker = recovery._worker
            self.assertTrue(worker.is_alive())
            self.assertIsNone(recovery.read(snapshot))
            self.assertIs(worker, recovery._worker)
        finally:
            release.set()
        self.finish()
        recovery.read(snapshot)["history"].clear()
        self.assertEqual(recovery.read(snapshot)["history"][0]["result"], "requested")
        self.api.StartServiceW.assert_called_once()
