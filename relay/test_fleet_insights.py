"""Synthetic in-memory readings only. No relay startup, network or host sampling."""
import json
import sqlite3
import unittest

import fleet_insights as insights


START = 1800000000


def sample(at, cpu=20, ram=30, disk=40, mount="C"):
    return dict(ts=START + at, cpu={"pct": cpu}, ram={"pct": ram},
                disks=[] if disk is None else [dict(pct=disk, mount=mount)])


class InsightsTest(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(":memory:")
        self.addCleanup(self.db.close)
        self.db.row_factory = sqlite3.Row
        insights.schema(self.db)

    def tick(self, at, row, owner="one", vm="vm"):
        insights.observe(self.db, owner, vm, row, START + at)

    def read(self, at, issues=(), status="online", owner="one", vm="vm"):
        return insights.describe(self.db, owner, vm, START + at, status, issues)

    def sequence(self, stop, start=0, step=10):
        for t in range(start, stop + 1, step):
            value = 60 + (t - start) / 100
            self.tick(t, sample(t, value, value + 1, value + 2))

    def test_waiting_missing_malformed_and_stale(self):
        self.assertIsNone(self.read(0)["score"])
        for t in range(0, 301, 10):
            self.tick(t, None)
        waiting = self.read(300, status="offline")
        self.assertIsNone(waiting["uptime_pct"])
        self.assertEqual(waiting["unknown_s"], 300)
        self.assertEqual(waiting["downtime_s"], 0)
        self.tick(310, sample(310, disk=None))
        self.assertIsNone(self.read(310)["score"])
        self.assertIn("disk", self.read(310)["reasons"][0])
        for t, bad in enumerate((True, -1, 101, float("nan"), float("inf"), "100"), 311):
            self.tick(t, sample(t, cpu=bad))
            self.assertIsNone(self.read(t)["score"])
            json.dumps(self.read(t), allow_nan=False)
        self.tick(320, sample(320, 0, 0, 0))
        self.assertEqual(self.read(320)["score"], 100)
        self.assertIsNone(self.read(320, status="stale")["score"])
        self.assertIsNone(self.read(341)["score"])  # Stalled evaluator, even with recent sample
        self.tick(350, sample(351))
        self.tick(360, sample(300))
        self.tick(370, None)
        self.assertIsNone(self.read(370)["score"])
        self.assertEqual(self.read(370)["trends"], {})

    def test_score_explains_pressure_and_active_incidents_only(self):
        self.tick(0, sample(0, 80, 90, 95))
        issues = [dict(severity="warning", acknowledged_at=START, title="Private"),
                  dict(severity="critical"), dict(severity="critical", resolved_at=START)]
        report = self.read(0, issues)
        self.assertEqual(report["score"], 30)
        self.assertEqual(len(report["reasons"]), 5)
        self.assertNotIn("Private", str(report))
        report = self.read(0, issues * 1000)
        self.assertEqual(report["score"], 0)
        self.assertIn("zero", report["reasons"][-1])
        self.assertLess(len(json.dumps(report)), 1500)

    def test_duplicate_and_out_of_order_never_revise_or_extend_sample(self):
        self.tick(0, sample(0))
        for t in (0, 10, 20, 30, 40):
            self.tick(t, sample(0, cpu=100))
            self.tick(t, sample(-1, cpu=100))
        self.assertEqual(self.read(40)["score"], 100)
        self.assertEqual(self.read(40)["observed_s"], 40)
        self.assertEqual(self.db.execute("SELECT sum(count) FROM fleet_trends").fetchone()[0], 3)
        for t in range(50, 121, 10):
            self.tick(t, sample(0))
        report = self.read(120, status="offline")
        self.assertIsNone(report["score"])
        self.assertEqual((report["observed_s"], report["downtime_s"], report["unknown_s"]), (75, 30, 45))
        self.assertEqual(report["uptime_pct"], 60)
        self.tick(130, sample(130))
        self.tick(140, sample(140))
        self.assertEqual(self.read(140)["observed_s"], 95)
        self.assertEqual(self.read(140)["downtime_s"], 40)

    def test_three_estimates_and_partial_bucket(self):
        self.sequence(1800)
        report = self.read(1800)
        for key, eta in zip(("cpu", "ram", "disk"), (1200, 1100, 1000)):
            trend = report["trends"][key]
            self.assertEqual(trend["rate_pph"], 36)
            self.assertEqual(trend["outlook"], "estimated")
            self.assertAlmostEqual(trend["eta_s"], eta, delta=1)
        self.assertLess(len(json.dumps(report)), 1500)
        self.tick(1810, sample(1810, 78.1, 79.1, 80.1, mount="D"))
        updated = self.read(1810)["trends"]
        self.assertIn("eta_s", updated["cpu"])
        self.assertEqual(updated["disk"], {"outlook": "need_data"})
        self.tick(1820, sample(1820, 78.2, None, 80.2))
        self.tick(1830, sample(1830, 78.3, 79.3, 80.3))
        self.assertEqual(self.read(1830)["trends"]["ram"]["outlook"], "need_data")

    def test_no_estimate_for_noisy_flat_distant_or_above_limit(self):
        for t in range(0, 1801, 10):
            self.tick(t, sample(t, 10 + t/100 + (t//300 % 2)*30, 50, 5 + t/200))
        trends = self.read(1800)["trends"]
        self.assertEqual(trends["cpu"]["outlook"], "unstable")
        self.assertEqual(trends["ram"]["outlook"], "no_rise")
        self.assertEqual(trends["ram"]["rate_pph"], 0)
        self.assertEqual(trends["disk"]["outlook"], "too_far")
        self.assertNotIn("eta_s", str(trends))
        self.tick(1810, sample(1810, 90, 99, 100))
        for trend in self.read(1810)["trends"].values():
            self.assertEqual(trend["outlook"], "at_limit")
            self.assertNotIn("eta_s", trend)

    def test_forecast_ages_with_the_sample_without_extending_its_deadline(self):
        for t in range(0, 1801, 10):
            self.tick(t, sample(t, 71.9 + t/100, 50, 70 + t/100))
        first = self.read(1800)["trends"]
        self.assertIn("eta_s", first["cpu"])
        self.tick(1820, None)
        aged = self.read(1820)["trends"]
        self.assertNotIn("eta_s", aged["cpu"])
        self.assertEqual(aged["disk"]["eta_s"], first["disk"]["eta_s"] - 20)

    def test_fullest_disk_resize_and_single_sample_spike(self):
        for t in range(0, 1801, 10):
            row = sample(t, 60 + t / 100, disk=65 + t / 100)
            row["disks"].append(dict(mount="D", pct=20))
            self.tick(t, row)
        self.assertIn("eta_s", self.read(1800)["trends"]["disk"])
        row = sample(1810, cpu=89, disk=83.1)
        row["disks"][0]["total"] = 100
        self.tick(1810, row)
        trends = self.read(1810)["trends"]
        self.assertEqual(trends["cpu"]["outlook"], "unstable")
        self.assertEqual(trends["disk"]["outlook"], "need_data")

    def test_short_evaluator_gap_and_publisher_gap_restart_history(self):
        self.sequence(1800)
        self.tick(1830, sample(1830))
        after = self.read(1830)
        self.assertEqual(after["unknown_s"], 30)
        self.assertEqual(after["observed_s"], 1800)
        self.assertEqual(after["trends"]["cpu"], {"outlook": "need_data"})
        self.sequence(3650, start=1840)
        self.assertIn("eta_s", self.read(3650)["trends"]["cpu"])
        for t in range(3660, 3700, 10):
            self.tick(t, None)
        self.tick(3700, sample(3700))
        self.assertEqual(self.read(3700)["trends"]["cpu"], {"outlook": "need_data"})
        self.tick(7500, sample(7500))
        self.assertEqual(self.read(7500)["downtime_s"], 0)
        self.assertEqual(self.read(7500)["unknown_s"], 3835)

    def test_restart_read_only_rollback_account_scope_and_forget(self):
        self.sequence(1800)
        self.tick(1800, sample(1800, cpu=99), owner="two")
        self.tick(1800, sample(1800, cpu=91), vm="other")
        self.assertTrue(self.db.in_transaction)
        self.db.commit()
        before = self.read(1800)
        reopened = sqlite3.connect(":memory:")
        self.addCleanup(reopened.close)
        self.db.backup(reopened)
        self.db = reopened
        self.db.execute("BEGIN")
        insights.schema(self.db)
        self.tick(1790, sample(1790))
        self.assertIsNone(self.read(1790)["score"])
        self.assertEqual(self.read(1800), before)
        insights.forget(self.db, "one", "vm")
        self.assertIsNone(self.read(1800)["score"])
        self.assertEqual(self.read(1800, owner="two")["score"], 80)
        self.assertEqual(self.read(1800, vm="other")["score"], 85)
        self.db.rollback()
        self.db.execute("PRAGMA query_only=ON")
        self.assertEqual(self.read(1800), before)

    def test_retention_and_bucket_splits(self):
        for t in range(3, 90004, 10):
            self.tick(t, sample(t))
        report = self.read(90003)
        self.assertEqual(report["observed_s"], 86103)
        self.assertEqual(report["unknown_s"], 0)
        self.assertEqual(report["uptime_pct"], 100)
        self.assertEqual(report["month_uptime_pct"], 100)
        self.assertEqual(report["month_observed_s"], 90000)
        self.assertLessEqual(self.db.execute("SELECT count(*) FROM fleet_coverage").fetchone()[0], 289)
        self.assertLessEqual(self.db.execute("SELECT count(*) FROM fleet_trends").fetchone()[0], 75)
        self.tick(180000, None)
        self.assertIsNone(self.read(180000)["uptime_pct"])
        self.assertEqual(self.read(180000)["unknown_s"], 86400)


if __name__ == "__main__":
    unittest.main()
