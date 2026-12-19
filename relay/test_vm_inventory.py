"""Synthetic publisher and relay tests. Never read Windows state or start a process."""
from contextlib import nullcontext
import json
import subprocess
import unittest
from unittest.mock import Mock, patch

import vm_inventory as inventory

NOW = 1_800_000_000


def sample(**changes):
    data = dict(at=NOW, software={"Git": "2.50"}, other=2, pending=0, reboot=False,
                disk="healthy", disk_c=30, zone_c=32, certs=[NOW + 40 * 86400])
    data.update(changes)
    return data


class WireTests(unittest.TestCase):
    def test_roundtrip_maximum(self):
        apps = dict.fromkeys(inventory._NAMES, "12345678.12345678.12345678.12345")
        value = sample(software=apps, certs=[253402300799] * 8)
        out = inventory.validate(value, NOW)
        raw = json.dumps(out, separators=(",", ":")).encode()
        self.assertLessEqual(len(raw), 6200)
        self.assertEqual(value, json.loads(raw))
        out["software"].clear()
        self.assertTrue(value["software"])
        self.assertIsNone(inventory.validate(None, NOW))

    def test_rejects_untrusted_fields_types_and_identifiers(self):
        for bad in [
            True, [], {}, sample(at=0), sample(at=NOW + 1), sample(at=True), sample(at=1.2),
            sample(url="https://invalid"), sample(pending=False), sample(pending=-1),
            sample(zone_c=151), sample(disk_c=0), sample(disk_c=float("nan")), sample(reboot=1),
            sample(disk="ok"), sample(disk=[]), sample(other=8193), sample(software=None),
            sample(software=[]), sample(software={"Git": "2.5\n"}), sample(software={"Git": "a" * 100}),
            sample(software={r"C:\Users\private": "1.2"}), sample(software={"Local app 33": "1"}),
            sample(software={"personal name": "1.2"}), sample(software={"Python": {"secret": 1}}),
            sample(certs=[True]), sample(certs=[0]), sample(certs=[253402300800]),
            sample(certs=["A" * 40]), sample(certs=[None] * 9), sample(certs={}),
        ]:
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                inventory.validate(bad, NOW)


class PublisherTests(unittest.TestCase):
    def setUp(self):
        self.env = {"RDPMONITOR_INVENTORY": "1"}
        self.enterContext(patch.object(inventory, "os", environ=self.env, path=inventory.os.path))
        self.enterContext(patch.object(inventory, "sys", platform="win32"))
        self.clock = self.enterContext(patch.object(inventory, "time"))
        self.clock.time.return_value = NOW
        self.clock.monotonic.return_value = 10
        self.enterContext(patch.object(inventory, "_system_directory", return_value="fixture"))
        self.run = self.enterContext(patch.object(inventory.subprocess, "run"))
        self.software = self.enterContext(patch.object(inventory, "_software", return_value=({}, 0)))
        self.thread = self.enterContext(patch.object(inventory, "threading")).Thread
        for key, value in dict(_settings_key=None, _running=False, _cache=None, _due=0).items():
            self.enterContext(patch.object(inventory, key, value))

    def complete(self):
        worker = self.thread.call_args.kwargs
        self.assertTrue(worker["daemon"])
        worker["target"](*worker["args"])

    def test_local_only_query_selection_and_privacy(self):
        thumb = "AC" * 20
        self.env["RDPMONITOR_INVENTORY_CERTS"] = thumb + "," + "B" * 40
        self.env["RDPMONITOR_INVENTORY_APPS"] = "Special Tool"
        self.run.side_effect = [
            Mock(stdout=b'{"certs":[1800000001,null],"disk":"warning","zone_c":94,"private":"secret"}'),
            Mock(stdout=b"3"),
        ]
        self.assertIsNone(inventory.read())
        self.run.assert_not_called()
        self.complete()
        value = inventory.read()
        self.assertEqual(value, sample(software={}, other=0, certs=[NOW+1, None], pending=3,
                                       disk="warning", disk_c=None, zone_c=94, reboot=None))
        self.software.assert_called_once_with({"special tool": "Local app 1"})
        health, updates = self.run.call_args_list
        self.assertIn(thumb.encode(), health.kwargs["input"])
        self.assertNotIn(thumb, str(health.args))
        self.assertNotIn("Special Tool", str(health.args))
        self.assertIn("Online = $false", updates.args[0][-1])
        self.assertIn("CanAutomaticallyUpgradeService = $false", updates.args[0][-1])
        for command in (health, updates):
            self.assertLessEqual(command.kwargs["timeout"], 45)
            self.assertIn("-NoProfile", command.args[0])
            self.assertFalse(command.kwargs.get("shell"))

    def test_bad_config_and_provider_failures_are_unknown(self):
        self.env.update(RDPMONITOR_INVENTORY_CERTS="bad command", RDPMONITOR_INVENTORY_APPS="a||b")
        self.run.side_effect = [OSError("private"), subprocess.TimeoutExpired("dummy", 1)]
        out = inventory._collect(*inventory._settings())
        self.assertEqual(out, dict.fromkeys(sample(), None) | {"at": NOW})
        self.assertNotIn("bad command", str(self.run.call_args_list))
        self.software.assert_not_called()

    def test_denied_registry_and_bad_json_keep_other_sources(self):
        self.software.side_effect = PermissionError("private")
        self.run.side_effect = [Mock(stdout=b'{"disk":"healthy","reboot":false}'), Mock(stdout=b"malformed")]
        self.assertEqual(inventory._collect({}, []), sample(software=None, other=None, certs=[],
                                                           disk_c=None, zone_c=None, pending=None))

    def test_nonblocking_cache_and_opt_out_during_refresh(self):
        with patch.object(inventory, "_collect", return_value=sample()):
            self.env.clear()
            self.assertIsNone(inventory.read())
            self.thread.assert_not_called()
            self.env["RDPMONITOR_INVENTORY"] = "1"
            for _ in range(10):
                self.assertIsNone(inventory.read())
            self.thread.assert_called_once()
            self.complete()
            inventory.read()["software"].clear()
            self.assertEqual(inventory.read(), sample())
            self.clock.monotonic.return_value += 300
            self.assertEqual(inventory.read(), sample())
            self.assertEqual(self.thread.call_count, 2)
            self.clock.time.return_value += 901
            self.assertIsNone(inventory.read())
            self.env.clear()
            self.assertIsNone(inventory.read())
            self.complete()
            self.assertIsNone(inventory._cache)
            self.env["RDPMONITOR_INVENTORY"] = "1"
            self.assertIsNone(inventory.read())

    def test_changed_selection_invalidates_cache_and_failed_worker_retries(self):
        with patch.object(inventory, "_collect", side_effect=[sample(), OSError("private"), sample()]):
            inventory.read()
            self.complete()
            self.env["RDPMONITOR_INVENTORY_CERTS"] = "A" * 40
            self.assertIsNone(inventory.read())
            self.complete()
            self.assertIsNone(inventory.read())
            self.clock.monotonic.return_value += 300
            self.assertIsNone(inventory.read())
            self.complete()
            self.assertEqual(inventory.read(), sample())


class RegistryTests(unittest.TestCase):
    def test_two_views_and_duplicate_versions(self):
        reg = Mock(KEY_WOW64_32KEY=1, KEY_WOW64_64KEY=2, KEY_READ=4)
        rows = [
            [("Git", "2.0"), ("Python 3.14.1 (64-bit)", "3.14.1"), ("Private Tool", "1.2")],
            [("Git", "1.0"), ("7-Zip 24.00 (x64)", "24.00"), (r"C:\private", "1.2"),
             ("Tailscale", "user@example.com"), ("My Editor", "1.3")],
        ]

        def open_key(parent, key, unused, flags):
            self.assertIn(flags, (5, 6))
            return nullcontext(rows[flags-5] if parent is reg.HKEY_LOCAL_MACHINE else parent[key])

        def query(key, field):
            if field == "SystemComponent":
                raise FileNotFoundError
            return key[{"DisplayName": 0, "DisplayVersion": 1}[field]], 1

        reg.OpenKey.side_effect = open_key
        reg.EnumKey.side_effect = lambda key, i: i
        reg.QueryInfoKey.side_effect = lambda key: (len(key),)
        reg.QueryValueEx.side_effect = query
        with patch.dict("sys.modules", winreg=reg):
            apps, other = inventory._software({"my editor": "Local app 1"})
            self.assertEqual(other, 2)
            self.assertEqual(apps, {"Git": None, "Python": "3.14.1", "7-Zip": "24.00",
                                    "Tailscale": None, "Local app 1": "1.3"})
            reg.QueryInfoKey.side_effect = lambda key: (4097,)
            self.assertEqual(inventory._software({}), (None, None))


class ObservationTests(unittest.TestCase):
    def observe(self, previous, current):
        checks = {}
        events = []
        inventory.observe(previous, current, NOW,
                          lambda kind, failed, title, severity="warning": checks.update({kind: (failed, severity)}),
                          lambda kind, title: events.append((kind, title)))
        return checks, events

    def test_timeline_handles_unknown_versions_and_caps_churn(self):
        before = sample(at=NOW-1, software={"Git": "1.9", "Tailscale": None, "Node.js": "20"})
        after = sample(software={"Git": "2.0", "Tailscale": "1.7", "Python": "3.14"})
        _, events = self.observe(before, after)
        self.assertEqual(len(events), 3)
        self.assertIn("1.9 to 2.0", events[0][1])
        self.assertIn("no longer detected", events[1][1])
        self.assertIn("Python", events[2][1])
        self.assertEqual(self.observe(None, after)[1], [])
        self.assertEqual(self.observe(before, sample(software=None, other=None))[1], [])
        many = sample(software=dict.fromkeys(inventory._NAMES, "1"))
        self.assertEqual(len(self.observe(before, many)[1]), 6)

    def test_unknown_stale_and_replayed_evidence_cannot_recover(self):
        unknown = dict.fromkeys(sample(), None) | {"at": NOW}
        for previous, current in [(None, None), (None, unknown), (None, sample(at=NOW-901)),
                                  (sample(), sample()), (sample(), sample(at=NOW-1))]:
            self.assertEqual(self.observe(previous, current), ({}, []))
        for certs in ([], [None], [None, NOW + 31*86400]):
            checks, _ = self.observe(None, sample(certs=certs))
            self.assertNotIn("inventory_expiry", checks)
            self.assertNotIn("inventory_expired", checks)

    def test_thresholds_expiry_and_recovery(self):
        bad = sample(pending=1, reboot=True, disk="unhealthy", disk_c=60, zone_c=90, certs=[NOW, None])
        checks, events = self.observe(None, bad)
        self.assertFalse(events)
        self.assertEqual(len(checks), 7)
        self.assertTrue(all(failed for failed, _ in checks.values()))
        self.assertEqual(checks["inventory_expired"], (True, "critical"))
        soon, _ = self.observe(None, sample(certs=[NOW + 30*86400]))
        self.assertEqual(soon["inventory_expiry"], (True, "warning"))
        self.assertFalse(soon["inventory_expired"][0])
        healthy, _ = self.observe(dict(bad, at=NOW-1), sample())
        self.assertEqual(checks.keys(), healthy.keys())
        self.assertFalse(any(failed for failed, _ in healthy.values()))

    def test_caller_can_roll_back_on_callback_error(self):
        with self.assertRaisesRegex(RuntimeError, "transaction"):
            inventory.observe(None, sample(), NOW, Mock(side_effect=RuntimeError("transaction")), Mock())


if __name__ == "__main__":
    unittest.main()
