"""Only synthetic WTS buffers and in-memory SQLite. No Windows calls or relay startup."""
import ctypes as ct
import json
import sqlite3
import unittest
from unittest.mock import patch

import vm_history as history


DAY = 86400
START = 20000 * DAY
A, B = "a" * 16, "b" * 16


def frame(at, active=(A,), disconnected=()):
    return dict(ts=START + at, active=list(active), disconnected=list(disconnected))


class FakeWts:
    def __init__(self, rows, fail=False, short=False):
        self.rows = (history._Session * len(rows))(*(history._Session(i, None, state) for i, state, _ in rows))
        self.protocol = {i: ct.c_ushort(protocol) for i, _, protocol in rows}
        self.fail, self.short = fail, short
        self.queries, self.freed = [], []

    def WTSEnumerateSessionsW(self, server, reserved, version, out, count):
        assert (server, reserved, version) == (None, 0, 1)
        ct.cast(out, ct.POINTER(ct.c_void_p))[0] = ct.addressof(self.rows)
        count._obj.value = len(self.rows)
        return True

    def WTSQuerySessionInformationW(self, server, sid, kind, out, size):
        assert server is None and kind == 16
        self.queries.append(sid)
        if self.fail:
            return False
        out._obj.value = ct.addressof(self.protocol[sid])
        size._obj.value = 1 if self.short else 2
        return True

    def WTSFreeMemory(self, buf):
        self.freed.append(ct.cast(buf, ct.c_void_p).value)


class SamplerTest(unittest.TestCase):
    def test_only_rdp_and_free_every_owned_buffer(self):
        api = FakeWts([(0, 4, 0), (1, 0, 0), (2, 0, 2), (3, 4, 2), (4, 6, 2), (5, 1, 2)])
        self.assertEqual(history._enumerate(api), {2: 0, 3: 4})
        self.assertEqual(api.queries, [1, 2, 3])
        self.assertEqual(api.freed, [ct.addressof(api.protocol[k]) for k in (1, 2, 3)] + [ct.addressof(api.rows)])
        for fail, short in ((True, False), (False, True)):
            api = FakeWts([(1, 0, 2)], fail, short)
            self.assertIsNone(history._enumerate(api))
            self.assertEqual(len(api.freed), 1 if fail else 2)
        for size in (57, 129):
            api = FakeWts([(i + 1, 0, 2) for i in range(size)])
            self.assertIsNone(history._enumerate(api))
            self.assertEqual(api.freed[-1], ct.addressof(api.rows))

    def test_alias_lifetime_size_and_failure(self):
        readings = [{5: 0}, {5: 4}, {}, {5: 0}, {i: 0 for i in range(1, 57)}, OSError()]
        with patch.object(history, "_windows", side_effect=readings), patch.object(history, "_aliases", {}), \
                patch.object(history, "os") as system, patch.object(history.time, "time", return_value=START):
            system.name = "nt"
            first = history.sessions()["active"]
            self.assertEqual(first, history.sessions()["disconnected"])
            self.assertEqual(history.sessions(), frame(0, ()))
            self.assertNotEqual(first, history.sessions()["active"])
            full = history.sessions()
            self.assertEqual(history.validate(full, START), full)
            self.assertEqual(len(full["active"]), 56)
            self.assertLessEqual(len(json.dumps(full).encode()), 1200)
            self.assertIsNone(history.sessions())
            system.name = "posix"
            self.assertIsNone(history.sessions())

    def test_untrusted_wire(self):
        self.assertIsNone(history.validate(None, START))
        self.assertEqual(history.validate(frame(3), START), frame(0))
        for bad in [True, [], {}, frame(-46), frame(11), dict(frame(0), user="private"),
                    dict(frame(0), ts=True), dict(frame(0), active=A), frame(0, [A], [A]),
                    frame(0, [1]), frame(0, [{}]), frame(0, [A, A]), frame(0, ["x" * 16]),
                    frame(0, [f"{i:016x}" for i in range(57)])]:
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                history.validate(bad, START)


class HistoryTest(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(":memory:")
        self.addCleanup(self.db.close)
        self.db.row_factory = sqlite3.Row
        history.schema(self.db)

    def put(self, t, rdp=None, cpu=25, ram=0, disk=65, owner="owner", vm="vm", **kwargs):
        row = dict(ts=START + t, cpu={"pct": cpu}, ram={"pct": ram},
                   disks=[dict(pct=0, mount="private"), dict(pct=disk)],
                   down_bps=1024, uptime_s=1234, rdp=rdp, **kwargs)
        history.observe(self.db, owner, vm, row, START + t)

    def read(self, t, at=None, owner="owner", vm="vm"):
        value = history.describe(self.db, owner, vm, START + t, START + at if at is not None else None)
        raw = json.dumps(value, allow_nan=False)
        self.assertLess(len(raw.encode()), 80000)
        for private in (A, B, "private"):
            self.assertNotIn(private, raw)
        return value

    def test_selection_gaps_and_navigation(self):
        self.assertIsNone(self.read(0)["snapshot"])
        self.put(0, hostname="private", sessions=["private"])
        self.put(10, cpu=0)
        self.put(110, cpu=99)
        self.assertEqual(self.read(1000)["snapshot"]["ts"], START + 110)
        self.assertIsNone(self.read(110, 20)["snapshot"])  # one missed evaluator tick
        self.assertEqual(self.read(110, 19)["snapshot"]["ts"], START + 10)
        self.assertIsNone(self.read(1000, -1)["snapshot"])
        point = self.read(110, 11)
        self.assertEqual((point["previous"], point["next"]), (START, START + 110))
        self.assertEqual(point["snapshot"], dict(ts=START + 10, cpu=0, ram=0, disk=65,
            down_bps=1024, up_bps=None, uptime_s=1234, rdp=None))
        gap = self.read(110, 55)
        self.assertIsNone(gap["snapshot"])
        self.assertIsNone(gap["sessions"])
        self.assertEqual((gap["previous"], gap["next"]), (START + 10, START + 110))
        for bad in (True, 1.5, 0, -1, "123", START + 111):
            with self.assertRaises(ValueError):
                history.describe(self.db, "owner", "vm", START + 110, bad)

    def test_per_session_evidence_and_no_lookahead(self):
        self.put(0, frame(0, [A, B]))
        self.put(10, frame(10, [B, A]))
        self.put(20, frame(20, [B], [A]))
        self.put(30, frame(30, [], [A]))  # B disappeared
        self.put(40, frame(40, [A]))
        self.put(50, frame(50, [A]))
        prior = self.read(50, 10)
        self.assertEqual(prior["sessions"], dict(since=START - 23 * 3600, peak=2, observed_s=10,
                                                   active_s=20, disconnects=0))
        middle = self.read(50, 20)["snapshot"]["rdp"]
        self.assertEqual(middle["active"], [[20, 0]])
        self.assertEqual(middle["disconnected"], [[10, 1]])
        latest = self.read(50)
        self.assertEqual(latest["sessions"], dict(since=START - 23 * 3600, peak=2, observed_s=50,
                                                   active_s=40, disconnects=1))
        self.assertEqual(latest["snapshot"]["rdp"]["active"], [[20, 1]])
        self.put(24 * 3600, frame(24 * 3600, []))
        self.assertEqual(self.read(DAY)["sessions"]["peak"], 0)

    def test_jumps_use_retained_points_without_filling_gaps(self):
        self.put(0)
        self.put(DAY + 100)
        self.put(2 * DAY + 310)
        view = self.read(2 * DAY + 310)
        self.assertEqual(view["jumps"], dict(hour=None, day=START + DAY + 100, week=None))
        self.assertIsNone(self.read(2 * DAY + 310, DAY + 310)["snapshot"])
        self.assertIsNone(self.read(2 * DAY + 310, DAY + 310)["jumps"]["day"])

    def test_optional_frame_is_independent_of_resource_clock(self):
        history.observe(self.db, "owner", "vm", dict(ts=START, rdp=frame(1)), START + 2)
        self.assertIsNone(self.read(2)["snapshot"]["rdp"])
        self.put(10, frame(4))
        self.put(20, frame(16))
        self.assertEqual(self.read(20)["sessions"]["active_s"], 12)
        self.put(30, frame(16))
        self.put(40, frame(35, [], [A]))
        self.assertEqual(self.read(40)["sessions"]["disconnects"], 0)
        self.put(70, frame(45))
        self.assertIsNone(self.read(70)["snapshot"]["rdp"])
        self.put(80, frame(80))
        self.put(100, frame(100, [], [A]))
        self.assertEqual(self.read(100)["sessions"]["disconnects"], 0)

    def test_stalled_clock_missing_duplicate_and_bad_frames_break_continuity(self):
        self.put(0, frame(0))
        self.put(10, frame(0))
        self.put(20, frame(20, [], [A]))
        self.put(30, frame(30))
        self.put(40, dict(frame(40), username="private"))
        self.put(50, frame(50, [], [A]))
        self.put(60, frame(60))
        history.observe(self.db, "owner", "vm", None, START + 70)
        self.put(80, frame(80, [], [A]))
        self.put(90, frame(90))
        self.put(120, frame(120, [], [A]))
        self.put(130, frame(130))
        self.put(130, frame(130))
        self.put(140, frame(140, [], [A]))
        self.put(139, frame(139), cpu=85)
        self.assertIsNone(self.read(139)["snapshot"])
        self.assertEqual(self.read(140)["sessions"]["disconnects"], 0)
        self.assertEqual(self.read(140)["sessions"]["active_s"], 0)
        self.assertIsNone(self.read(140, 10)["snapshot"]["rdp"])
        self.assertIsNone(self.read(140, 40)["snapshot"]["rdp"])
        for stamp in (START, START + 201, True):
            history.observe(self.db, "owner", "vm", dict(ts=stamp), START + 200)
        self.assertEqual(self.read(200)["snapshot"]["ts"], START + 140)

    def test_hour_and_weekday_means_do_not_use_current_or_future_periods(self):
        self.put(0, cpu=0, disk=None)
        self.put(10, cpu=20, disk=30)
        self.put(3600, cpu=70, ram=None, disk=90)
        self.put(DAY, cpu=40)
        self.put(7 * DAY, cpu=100)
        self.put(7 * DAY + 3600, cpu=90)
        self.put(8 * DAY, cpu=80)
        view = self.read(8 * DAY, 7 * DAY)["baselines"]
        self.assertEqual(view["hour"]["cpu"], dict(mean=20, samples=3))
        self.assertEqual(view["weekday"]["cpu"], dict(mean=30, samples=3))
        self.assertEqual(view["weekday"]["disk"], dict(mean=60, samples=2))
        self.assertEqual(view["weekday"]["ram"], dict(mean=0, samples=2))
        self.assertEqual(self.read(8 * DAY, 0)["baselines"]["hour"]["ram"], dict(mean=None, samples=0))

    def test_isolation_forget_and_rollback(self):
        self.put(0, frame(0))
        self.put(0, cpu=3, owner="other")
        self.put(0, cpu=5, vm="another")
        self.db.commit()
        self.put(10, frame(10))
        self.db.rollback()
        self.assertEqual(self.read(10)["snapshot"]["ts"], START)
        history.forget(self.db, "owner", "vm")
        self.assertIsNone(self.read(10)["snapshot"])
        self.assertEqual(self.read(10, owner="other")["snapshot"]["cpu"], 3)
        self.assertEqual(self.read(10, vm="another")["snapshot"]["cpu"], 5)
        self.db.rollback()
        self.assertEqual(self.read(10)["sessions"]["peak"], 1)
        history.forget(self.db, "owner", "vm")
        for table in ("state", "points", "hours"):
            self.assertFalse(self.db.execute("SELECT 1 FROM vm_history_" + table +
                " WHERE owner='owner' AND vm='vm'").fetchone())

    def test_bounded_points_buckets_and_old_evidence(self):
        for t in range(0, 7201, 10):
            self.put(t, frame(t))
        self.assertLessEqual(self.db.execute("SELECT count(*) FROM vm_history_points").fetchone()[0], 375)
        self.assertIsNone(self.read(7200, 100)["snapshot"])
        self.assertEqual(self.read(7200, 300)["snapshot"]["ts"], START + 300)
        end = 31 * DAY
        for t in range(3 * 3600, end, 3600):
            self.put(t)
        self.put(end, frame(end, [f"{i:016x}" for i in range(56)]))
        self.assertLessEqual(self.db.execute("SELECT count(*) FROM vm_history_hours").fetchone()[0], 673)
        self.assertIsNone(self.read(end, 0)["snapshot"])
        self.assertEqual(len(self.read(end)["snapshot"]["rdp"]["active"]), 56)
        history.observe(self.db, "owner", "vm", None, START + 60 * DAY)
        self.assertIsNone(self.read(60 * DAY)["snapshot"])
        self.assertFalse(self.db.execute("SELECT 1 FROM vm_history_points").fetchone())
        self.assertFalse(self.db.execute("SELECT 1 FROM vm_history_hours").fetchone())


if __name__ == "__main__":
    unittest.main()
