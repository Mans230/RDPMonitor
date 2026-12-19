import unittest

from bandwidth import NetworkHistory


def counters(sent, received, adapter="eth"):
    return {adapter: {"bytes_sent": sent, "bytes_recv": received}}


class NetworkHistoryTests(unittest.TestCase):
    def setUp(self):
        self.history = NetworkHistory()

    def observe(self, sample, seconds, wall=None):
        self.history.observe(sample, sampled_at=1000 + seconds if wall is None else wall, monotonic_at=seconds)

    def snapshot(self, seconds, wall=None):
        return self.history.snapshot(now=1000 + seconds if wall is None else wall, monotonic_now=seconds)

    def test_baseline_and_restart_have_no_measured_point(self):
        self.observe(counters(30000, 20000), 0)
        self.assertEqual(self.snapshot(0)["status"], "warming_up")
        self.assertEqual(self.snapshot(0)["points"], [])
        self.observe(counters(30050, 20120), 2.5)
        snap = self.snapshot(2.5)
        self.assertEqual(snap["points"], [
            {"start": 1000, "t": 1002.5, "seconds": 2.5, "down_bytes": 120, "up_bytes": 50}
        ])
        self.assertEqual(snap["adapters"], [{"name": "eth", "up": 20.0, "down": 48.0, "reset": False}])
        self.history = NetworkHistory()
        self.observe(counters(30050, 20120), 4)
        self.assertEqual(self.snapshot(4)["points"], [])

    def test_aggregate_and_measured_zero(self):
        sample = counters(10, 20) | counters(100, 200, "vpn")
        self.observe(sample, 0)
        self.observe(sample, 2)
        self.observe(counters(15, 21) | counters(107, 210, "vpn"), 4)
        self.assertEqual(self.snapshot(4)["status"], "measured")
        self.assertEqual([(p["up_bytes"], p["down_bytes"]) for p in self.snapshot(4)["points"]], [(0, 0), (12, 11)])
        self.assertEqual(self.snapshot(4)["adapters"], [
            {"name": "eth", "up": 2.5, "down": 0.5, "reset": False},
            {"name": "vpn", "up": 3.5, "down": 5.0, "reset": False},
        ])

    def test_disappearance_reset_and_bad_collection_leave_gaps(self):
        self.observe(counters(10, 20) | counters(55, 55, "vpn"), 0)
        self.observe(counters(12, 22), 2)
        self.assertEqual(self.snapshot(2)["status"], "adapters_changed")
        self.observe(counters(1, 23), 4)
        self.assertEqual(self.snapshot(4)["status"], "counter_reset")
        self.observe(counters(2, 24), 6)
        self.observe(None, 8)
        self.assertEqual(self.snapshot(8)["status"], "unavailable")
        self.observe(counters(100, 200), 10)
        self.assertEqual(self.snapshot(10)["status"], "warming_up")
        self.assertEqual([p["start"] for p in self.snapshot(10)["points"]], [1004])
        self.observe(counters(101, 202), 12)
        self.assertEqual([p["start"] for p in self.snapshot(12)["points"]], [1004, 1010])

    def test_snapshot_since_returns_only_new_points(self):
        self.observe(counters(10, 20), 0)
        self.observe(counters(14, 28), 2)
        self.observe(counters(18, 36), 4)
        snap = self.history.snapshot(now=1004, monotonic_now=4, since=1002)
        self.assertEqual([point["start"] for point in snap["points"]], [1002])

    def test_delayed_sample_and_stale_snapshot_do_not_reuse_old_rate(self):
        self.observe(counters(10, 20), 0)
        self.observe(counters(20, 40), 2)
        self.assertEqual(self.snapshot(20)["status"], "stale")
        self.assertEqual(self.snapshot(20)["as_of"], 1020)
        self.observe(counters(40, 80), 20)
        self.assertEqual(self.snapshot(20)["status"], "sampling_gap")
        self.observe(counters(41, 82), 22)
        self.assertEqual([p["seconds"] for p in self.snapshot(22)["points"]], [2, 2])

    def test_backwards_clock_discards_conflicting_timestamps(self):
        self.observe(counters(10, 20), 0)
        self.observe(counters(20, 40), 2)
        self.observe(counters(30, 60), 4, wall=920)
        self.assertEqual(self.snapshot(4, wall=920)["status"], "clock_changed")
        self.assertEqual(self.snapshot(4, wall=920)["points"], [])
        self.observe(counters(31, 63), 6, wall=922)
        self.assertEqual(self.snapshot(6, wall=922)["points"][0]["down_bytes"], 3)

    def test_retention_uses_whole_intervals_and_bounds_point_count(self):
        self.history = NetworkHistory(retention_seconds=12, max_points=3)
        for second in range(7):
            self.observe(counters(second, second), second)
        self.assertEqual(len(self.snapshot(6)["points"]), 3)
        self.assertEqual(self.snapshot(15.5)["points"][0]["start"], 1004)
        self.assertEqual(self.snapshot(20)["points"], [])

    def test_unusable_raw_counter_restarts_the_baseline(self):
        self.observe(counters(10, 20), 0)
        self.observe(counters(-1, 21), 2)
        self.assertEqual(self.snapshot(2)["status"], "unavailable")
        self.observe(counters(500, 1000), 4)
        self.assertEqual(self.snapshot(4)["status"], "warming_up")
        self.assertEqual(self.snapshot(4)["points"], [])

    def test_session_totals_only_count_measured_intervals(self):
        self.observe(counters(100, 200), 0)
        self.assertEqual(self.snapshot(0)["session"],
                         {"start": 1000, "down_bytes": 0, "up_bytes": 0})
        self.observe(counters(150, 260), 2)
        self.assertEqual(self.snapshot(2)["session"],
                         {"start": 1000, "down_bytes": 60, "up_bytes": 50})
        self.observe(counters(140, 250), 4)
        self.assertEqual(self.snapshot(4)["status"], "counter_reset")
        self.assertEqual(self.snapshot(4)["adapters"], [{"name": "eth", "up": None, "down": None, "reset": True}])
        self.assertEqual(self.snapshot(4)["session"],
                         {"start": 1000, "down_bytes": 60, "up_bytes": 50})
        self.observe(counters(180, 320), 6)
        self.assertEqual(self.snapshot(6)["session"],
                         {"start": 1000, "down_bytes": 130, "up_bytes": 90})
        self.observe(counters(190, 340), 9)
        self.assertEqual(self.snapshot(30)["status"], "stale")
        self.assertEqual(self.snapshot(30)["session"],
                         {"start": 1000, "down_bytes": 150, "up_bytes": 100})

    def test_backwards_clock_restarts_session_totals(self):
        self.observe(counters(10, 20), 0)
        self.observe(counters(20, 40), 2)
        self.observe(counters(30, 60), 4, wall=920)
        self.assertEqual(self.snapshot(4, wall=920)["session"],
                         {"start": 920, "down_bytes": 0, "up_bytes": 0})
        self.observe(counters(31, 63), 6, wall=922)
        self.assertEqual(self.snapshot(6, wall=922)["session"],
                         {"start": 920, "down_bytes": 3, "up_bytes": 1})
