"""Synthetic read-only desktop checks. No relay, host collectors, or Tk required."""
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest
from unittest.mock import patch

import desktop_health as desktop
import fleet_insights
import vm_history


NOW = 1_800_000_000
VM = "a" * 32
OTHER = "b" * 32


class DesktopTest(unittest.TestCase):
    def setUp(self):
        root = Path(__file__).resolve().parents[1]
        runtime = next((p for p in root.parents if p.name == "test-runtime"), root / "test-runtime")
        fixtures = runtime / "advanced" / "fixtures"
        fixtures.mkdir(parents=True, exist_ok=True)
        tmp = tempfile.TemporaryDirectory(dir=fixtures)
        self.addCleanup(tmp.cleanup)
        self.path = Path(tmp.name) / "synthetic.db"
        db = self.db = sqlite3.connect(self.path)
        self.addCleanup(db.close)
        self.enterContext(patch("fleet_view.socket.gethostname", return_value="Fixture"))
        for module in (desktop.app_watch, desktop.watch_recovery, desktop.vm_inventory):
            self.enterContext(patch.object(module, "read", side_effect=AssertionError))
        self.enterContext(patch.object(vm_history, "sessions", side_effect=AssertionError))
        # Supply only columns needed for reporting. No credentials or Flask dependency.
        db.executescript("""
            CREATE TABLE machines(id,owner,label);
            CREATE TABLE fleet_state(owner,vm,first_seen,last_seen,detail);
            CREATE TABLE fleet_clock(id,evaluated);
            CREATE TABLE fleet_events(id,owner,vm,kind,title,at);
            CREATE TABLE fleet_incidents(id,owner,vm,kind,severity,title,opened_at,acknowledged_at,resolved_at);
            CREATE TABLE fleet_notice(incident,muted_until,outcome);
            CREATE TABLE vm_tools(owner,vm,at,detail,PRIMARY KEY(owner,vm));
            CREATE TABLE vm_plans(owner,vm,version,currency,subscription,storage,renewal,steps);
        """)
        fleet_insights.schema(db)
        vm_history.schema(db)
        db.execute("INSERT INTO fleet_clock VALUES(1,?)", (NOW,))
        db.executemany("INSERT INTO machines VALUES(?,?,?)",
                       [(VM, "home", "Remote"), (OTHER, "other", "Forbidden")])
        db.executemany("INSERT INTO fleet_state VALUES(?,?,?,?,?)",
                       [(owner, vm, NOW, NOW, json.dumps(dict(cpu=0, ram=65, disk=55)))
                        for owner, vm in (("home", "local"), ("home", VM), ("other", OTHER))])
        db.execute("INSERT INTO vm_plans VALUES('home','local',1,'EUR',0,1234,?,?)",
                   (NOW // 86400 * 86400, json.dumps(dict(access=NOW - 30))))
        self.watch = dict(at=NOW, items=[
            dict(id="api", label="Service A", type="service", status="stopped", downtime_s=30,
                 uptime_s=None, cpu=None, memory_mb=None, exits=2, growth=False, over_budget=False),
            dict(id="job", label="Worker", type="app", status="running", uptime_s=15, cpu=0,
                 memory_mb=245, exits=0, growth=True, over_budget=True)],
            recovery=dict(history=[dict(id="api", at=NOW - 1, result="requested")]))
        self.inv = dict(at=NOW, pending=0, reboot=None, disk="healthy", disk_c=50, zone_c=None,
                        certs=[None, NOW, NOW + 100], software={"Python": "3.14"}, other=2)
        self.write_tools()
        for ts, cpu in ((NOW - 604800, 17), (NOW - 10, 11), (NOW, 0)):
            rdp = dict(ts=ts, active=["c"*16], disconnected=[])
            vm_history.observe(db, "home", "local", dict(ts=ts, cpu=dict(pct=cpu), rdp=rdp), ts)
        db.commit()

    def write_tools(self):
        self.db.execute("INSERT OR REPLACE INTO vm_tools VALUES('home','local',?,?)",
                        (NOW, json.dumps(dict(watchdog=self.watch, inventory=self.inv))))

    def read(self, **kwargs):
        self.db.commit()
        data, _ = desktop.snapshot(self.path, NOW, **kwargs)
        return desktop.tables(data, kwargs.get("vm"))

    def test_read_only_and_owner_scoped(self):
        for owner, vm in (("other", "local"), ("other", VM), ("home", OTHER)):
            self.db.execute("INSERT INTO vm_plans VALUES(?,?,1,'USD',99999,0,NULL,'{}')", (owner, vm))
            self.db.execute("INSERT INTO vm_tools VALUES(?,?,?,?)", (owner, vm, NOW,
                            json.dumps(dict(inventory=dict(self.inv, software={"Git": "1.2"})))))
            vm_history.observe(self.db, owner, vm, dict(ts=NOW, cpu=dict(pct=99)), NOW)
        self.db.commit()
        before = self.path.read_bytes()
        rows = self.read()
        for forbidden in ("Forbidden", "USD", "Git", "99.0%", "c"*16):
            self.assertNotIn(forbidden, str(rows))
        self.assertEqual(set(rows["Compare"]), {"local", VM})
        self.assertEqual(rows["Compare"]["local"][3:6], ("0%", "65%", "55%"))
        self.assertEqual(rows["Plans"]["local"][1:3], ("EUR 0.00", "EUR 12.34"))
        self.assertIn("today", rows["Plans"]["local"][3])
        self.assertEqual(rows["Plans"]["local"][4:7], ("1/6", "Unchecked", desktop.stamp(NOW - 30)))
        self.assertEqual(rows["Compare"]["local"][-4:], rows["Plans"]["local"][1:5])
        self.assertEqual(list(self.read(vm=VM)["Compare"]), [VM])
        self.assertFalse(any(self.read(vm=OTHER).values()))
        self.assertEqual(before, self.path.read_bytes())
        missing = self.path.with_name("missing.db")
        with self.assertRaises(sqlite3.OperationalError):
            desktop.snapshot(missing, NOW)
        self.assertFalse(missing.exists())

    def test_plan_totals_separate_currencies_and_unknown_amounts(self):
        self.db.execute("INSERT INTO vm_plans VALUES('home',?,1,'USD',300,NULL,NULL,'{}')", (VM,))
        plans = self.read(page="Plans")["Plans"]
        self.assertEqual(plans["total:EUR"][:3], ("Total EUR 12.34", "EUR 0.00", "EUR 12.34"))
        self.assertEqual(plans["total:USD"][:3], ("Total USD 3.00", "USD 3.00", "—"))
        self.assertEqual(list(self.read(page="Plans", vm=VM)["Plans"]), [VM])
        self.db.execute("UPDATE vm_plans SET currency='EUR' WHERE vm=?", (VM,))
        plans = self.read(page="Plans")["Plans"]
        self.assertEqual(plans["total:EUR"][:3], ("Total EUR 15.34", "EUR 3.00", "EUR 12.34"))
        self.assertNotIn("total:USD", plans)

    def test_inventory_and_watchdog(self):
        rows = self.read(vm="local")
        inv = str(rows["Inventory"])
        for expected in ("Python", "3.14", "Expired", "Due within 30 days", "Unknown", "50 °C", "healthy"):
            self.assertIn(expected, inv)
        watch = list(rows["Watchdog"].values())
        self.assertEqual(watch[0][3:6], ("Stopped", "Unknown", "30"))
        self.assertEqual(watch[1][3:7], ("Running", "15", "—", "0%"))
        self.assertIn("Memory growth, Over budget", watch[1])
        self.assertEqual(watch[2][1:], (desktop.stamp(NOW - 1), "Service A", "Start requested"))

    def test_independent_source_freshness(self):
        self.watch["at"], self.inv["at"] = NOW - 90, NOW - 900
        self.write_tools()
        rows = self.read()
        self.assertIn("Running", str(rows["Watchdog"]))
        self.assertIn("Python", str(rows["Inventory"]))
        self.watch["at"] -= 1
        self.inv["at"] -= 1
        self.write_tools()
        rows = self.read()
        self.assertNotIn("Running", str(rows["Watchdog"]))
        self.assertIn("Stale watchdog", str(rows["Watchdog"]))
        self.assertIn("Start requested", str(rows["Watchdog"]))
        self.assertNotIn("Python", str(rows["Inventory"]))
        self.assertIn("Stale inventory", str(rows["Inventory"]))
        self.watch["at"] = self.inv["at"] = NOW + 1
        self.write_tools()
        rows = self.read()
        self.assertNotIn("Service A", str(rows["Watchdog"]))
        self.assertNotIn("healthy", str(rows["Inventory"]))

    def test_contact_and_evaluator_must_both_be_fresh(self):
        for age in (46, -1):
            for clock in ("fleet_clock", "fleet_state"):
                with self.subTest(clock=clock, age=age):
                    self.db.execute("UPDATE fleet_clock SET evaluated=?", (NOW - age if clock == "fleet_clock" else NOW,))
                    self.db.execute("UPDATE fleet_state SET last_seen=?", (NOW - age if clock == "fleet_state" else NOW,))
                    rows = self.read()
                    self.assertNotIn("Running", str(rows["Watchdog"]))
                    self.assertNotIn("healthy", str(rows["Inventory"]))
                    self.assertEqual(rows["Compare"]["local"][3:6], ("—", "—", "—"))
                    self.assertIn(desktop.stamp(NOW), str(rows["History"]))
                    self.assertIn("EUR 12.34", str(rows["Plans"]))

    def test_history_navigation_gaps_and_baselines(self):
        data, _ = desktop.snapshot(self.path, NOW, vm="local", page="History")
        history = next(m["history"] for m in data["machines"] if m["id"] == "local")
        links = desktop._navigation(history)
        self.assertEqual(links["Previous"], NOW - 10)
        self.assertEqual(links["−1 week"], NOW - 604800)
        self.assertNotIn("Next", links)
        rows = desktop.tables(data, "local")["History"]
        self.assertIn("17.00% (1 samples)", rows["local:0"])
        self.assertIn("Combined active (s)', 10", str(rows))
        past = self.read(vm="local", page="History", at=links["Previous"])["History"]
        self.assertIn("11.0%", past["local:0"])
        self.assertNotIn("Combined active (s)', 10", str(past))
        gap = self.read(vm="local", page="History", at=NOW - 60)["History"]
        self.assertEqual(list(gap.values()), [("Fixture", desktop.stamp(NOW - 60), "No point in the last 10 s")])

    def test_optional_schema_rollback_and_unrequested_reads(self):
        with patch.object(vm_history, "describe", side_effect=AssertionError), \
                patch.object(desktop, "_tools", side_effect=AssertionError), \
                patch.object(desktop, "_plan", side_effect=AssertionError):
            self.assertFalse(self.read(page="Fleet")["History"])
        self.db.execute("DROP TABLE vm_tools")
        self.db.execute("DROP TABLE vm_plans")
        self.db.execute("DROP TABLE vm_history_points")
        rows = self.read()
        self.assertEqual(rows["Fleet"]["local"][2], "0%")
        self.assertEqual(rows["Compare"]["local"][-4:], ("—",)*4)
        self.assertIn("unavailable", str(rows["History"]))

    def test_owner_rotation_and_ambiguous_owner(self):
        self.db.execute("INSERT INTO fleet_state VALUES('other','local',?,?, '{}')", (NOW, NOW))
        with self.assertRaises(ValueError):
            self.read()
        self.db.execute("DELETE FROM fleet_state WHERE owner='home' AND vm='local'")
        rows = self.read()
        self.assertEqual(set(rows["Compare"]), {"local", OTHER})
        for forbidden in ("Worker", "Python", "EUR", "Remote", "17.00%"):
            self.assertNotIn(forbidden, str(rows))

    def test_bad_optional_sections_are_isolated(self):
        self.watch["items"][0]["command"] = "forbidden"
        self.write_tools()
        self.db.execute("UPDATE vm_plans SET steps='{'")
        rows = self.read()
        self.assertIn("Python", str(rows["Inventory"]))
        self.assertNotIn("forbidden", str(rows))
        self.assertNotIn("Worker", str(rows))
        self.assertNotIn("EUR", str(rows))
        self.db.execute("UPDATE vm_tools SET detail='['")
        self.assertEqual(self.read()["Fleet"]["local"][2], "0%")
