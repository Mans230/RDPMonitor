# Isolated backend tests for the read-only alert-status projection exposed by
# GET /api/stats?view=alert-status. No live psutil endpoints and no rdp_monitor
# import (that module has prohibited side effects): LIVE is a fixture snapshot
# and config comes from a temporary RDPDIR with fixed time.
import json
import os
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "webconsole"))
os.environ["RDPWC_NO_INIT"] = "1"
import RDPWebConsole as wc  # noqa: E402


def _snapshot(**overrides):
    snap = {
        "ts": time.time() - 3,
        "cpu": {"pct": 31.0},
        "ram": {"pct": 62.5},
        "disks": [
            {"mount": "C:\\", "pct": 41.0},
            {"mount": "D:\\", "pct": 91.5},
            {"mount": "E:\\", "pct": None},
            {"mount": "", "pct": 5.0},
        ],
    }
    snap.update(overrides)
    return snap


_BASE_CONFIG = {
    "cpu_alert_threshold": 60,
    "ram_alert_threshold": 70,
    "danger_threshold": 85,
    "critical_threshold": 95,
    "disk_threshold": 90,
    "muted_until": 0,
}


class AlertStatusProjectionTests(unittest.TestCase):
    def setUp(self):
        runtime = ROOT / "test-runtime"
        runtime.mkdir(exist_ok=True)
        self._tmp = tempfile.TemporaryDirectory(dir=runtime)
        self.addCleanup(self._tmp.cleanup)
        self.config = dict(_BASE_CONFIG)
        p1 = mock.patch.object(wc, "RDPDIR", self._tmp.name)
        p2 = mock.patch.object(wc.time, "time", return_value=1_000_000.0)
        for p in (p1, p2):
            p.start()
            self.addCleanup(p.stop)

    def write_config(self, extra=None):
        (Path(self._tmp.name) / "config.json").write_text(json.dumps(dict(self.config, **(extra or {}))))

    def test_partial_sample_has_no_synthetic_readings(self):
        self.write_config()
        status = self.run_projection(ts=True, cpu="invalid", ram=[1], disks=1)
        self.assertEqual(status["ts"], 0)
        self.assertIsNone(status["cpu"])
        self.assertIsNone(status["ram"])
        self.assertEqual(status["disks"], {})

    def run_projection(self, **overrides):
        """Returns the projection dict, or None when the projection fails closed."""
        try:
            return wc.alert_status_projection(_snapshot(**overrides))
        except ValueError:
            return None

    def test_full_projection_shape_and_values(self):
        self.write_config()
        out = self.run_projection()
        self.assertEqual(out["version"], 1)
        self.assertEqual(out["now"], 1_000_000)
        self.assertEqual(int(out["ts"]), int(time.time() - 3))
        self.assertEqual(out["cpu"], 31.0)
        self.assertEqual(out["ram"], 62.5)
        self.assertEqual(out["disks"], {"C:\\": 41.0, "D:\\": 91.5})
        self.assertEqual(
            out["policy"],
            {"cpu": 60.0, "ram": 70.0, "danger": 85.0, "critical": 95.0, "disk": 90.0})
        self.assertIs(out["muted"], False)
        self.assertEqual(set(out), {"version", "now", "ts", "cpu", "ram", "disks", "policy", "muted"})
        self.assertNotIn("config", out)
        self.assertNotIn("err", out)
        self.assertNotIn("apps", out)

    def test_only_disk_identifiers_exposed(self):
        self.write_config()
        out = self.run_projection()
        self.assertEqual(set(out["disks"]), {"C:\\", "D:\\"})

    def test_muted_until_future_marks_muted(self):
        self.write_config({"muted_until": 1_000_000 + 600})
        self.assertIs(self.run_projection()["muted"], True)

    def test_numeric_mute_matches_monitor_and_invalid_mute_fails_closed(self):
        self.write_config({"muted_until": 5})
        self.assertIs(self.run_projection()["muted"], False)
        self.write_config({"muted_until": "1000600"})
        self.assertTrue(self.run_projection()["muted"])
        self.write_config({"muted_until": "soon"})
        self.assertIsNone(self.run_projection())

    def test_non_numeric_threshold_fails_closed(self):
        self.write_config({"cpu_alert_threshold": "fast"})
        self.assertIsNone(self.run_projection())
        self.write_config({"danger_threshold": None})
        self.assertIsNone(self.run_projection())

    def test_missing_threshold_fails_closed(self):
        for key in ("cpu_alert_threshold", "ram_alert_threshold", "danger_threshold",
                    "critical_threshold", "disk_threshold"):
            broken = dict(self.config)
            del broken[key]
            (Path(self._tmp.name) / "config.json").write_text(json.dumps(broken))
            self.assertIsNone(self.run_projection(), key)

    def test_out_of_range_threshold_fails_closed(self):
        self.write_config({"cpu_alert_threshold": 0})
        self.assertIsNone(self.run_projection())
        self.write_config({"disk_threshold": 100})
        self.assertIsNone(self.run_projection())

    def test_broken_config_file_fails_closed(self):
        (Path(self._tmp.name) / "config.json").write_text("{nope")
        self.assertIsNone(self.run_projection())
        os.unlink(Path(self._tmp.name) / "config.json")
        # Missing file: rdpm_config() yields {}. Required thresholds cannot come
        # from defaults nobody configured — still fail closed.
        self.assertIsNone(self.run_projection())

    def test_ts_zero_when_sampler_missing(self):
        self.write_config()
        out = self.run_projection(ts=0)
        self.assertEqual(out["ts"], 0)
        self.assertEqual(out["cpu"], 31.0)
        self.assertEqual(out["disks"], {"C:\\": 41.0, "D:\\": 91.5})

    def test_ts_zero_when_sample_ts_not_a_number(self):
        self.write_config()
        self.assertEqual(self.run_projection(ts="later")["ts"], 0)

    def test_live_without_sample_ts_still_reports_values(self):
        self.write_config()
        snap = _snapshot()
        del snap["ts"]
        proj = wc.alert_status_projection(snap)
        self.assertEqual(proj["ts"], 0)
        self.assertEqual(proj["cpu"], 31.0)


if __name__ == "__main__":
    unittest.main()
