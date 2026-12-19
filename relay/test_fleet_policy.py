"""Synthetic SQLite and Flask fixtures only. No sampler, host commands or network."""
from contextlib import closing
import hashlib
from pathlib import Path
import sqlite3
import tempfile
import unittest

from flask import Flask, abort, request

import fleet_policy as policy


VM = "a"*32
OTHER = "b"*32
RULE = dict(enabled=True, severity="critical", threshold=80, recovery=65, duration=30, recovery_duration=20)


class PolicyTest(unittest.TestCase):
    def setUp(self):
        directory = Path(__file__).resolve().parent
        tmp = tempfile.TemporaryDirectory(dir=directory if "test-runtime" in directory.parts else None)
        self.addCleanup(tmp.cleanup)
        self.db = Path(tmp.name)/"policy.db"
        self.now = 1800000000
        self.config = {"owner": "primary"}
        self.checks = []
        with closing(sqlite3.connect(self.db)) as conn, conn:
            conn.execute("CREATE TABLE machines(id TEXT PRIMARY KEY, owner TEXT, label TEXT)")
            conn.executemany("INSERT INTO machines VALUES(?,?,?)", [(VM, "alice", "My VM"), (OTHER, "bob", "Other")])
        self.restart()

    def restart(self):
        def account(conn):
            owner = request.headers.get("User")
            if owner not in ("alice", "bob", "primary"):
                abort(401)
            return owner

        app = Flask(__name__)
        app.testing = True
        policy.install(app, self.config, self.db, account, lambda: self.now)
        self.client = app.test_client()

    def post(self, op="read", user="alice", vm=VM, status=200, **args):
        result = self.client.post("/google/policy", headers={"User": user}, json=dict(vm=vm, op=op, **args))
        self.assertEqual(result.status_code, status, result.data[:200])
        return result.json if status == 200 else None

    def save(self, base=0, **changes):
        return self.post("save", base=base, policy={**policy.defaults(), **changes})["versions"]

    def summary(self):
        with closing(sqlite3.connect(self.db)) as conn:
            return policy.read(conn, "alice", VM, self.now)

    def evaluate(self, row):
        def check(kind, failed, title, severity="warning"):
            self.checks.append((kind, failed, severity))
        with closing(sqlite3.connect(self.db)) as conn, conn:
            policy.evaluate(conn, "alice", VM, row, self.now, check)

    def sample(self, delta, cpu, age=0, **rest):
        self.now += delta
        self.evaluate(dict(ts=self.now-age, cpu=dict(pct=cpu), **rest))

    def test_scoped_read_save_restore_and_rotation(self):
        self.assertEqual(self.client.get("/google/policy").status_code, 401)
        self.assertEqual(self.post()["name"], "My VM")
        self.post(user="expired", status=401)
        self.post(vm="local", status=404)
        self.post(vm=OTHER, status=404)
        self.post(user="primary", status=404)
        self.post("save", user="bob", base=0, policy=policy.defaults(), status=404)
        self.post("restore", user="bob", base=0, version=0, status=404)
        self.post("save", user="primary", vm="local", base=0, policy=dict(policy.defaults(), alias="Private"))
        self.save(alias="  First  ", group="Dev", favorite=True, notifications=False, tags=["linux", "east"])
        machines = self.client.get("/google/policy", headers={"User": "alice"}).json["machines"]
        self.assertEqual(machines, [dict(id=VM, alias="First", group="Dev", favorite=True, notifications=False,
                                         tags=["linux", "east"], maintenance=False, maintenance_until=None)])
        self.assertEqual(self.post(user="bob", vm=OTHER)["versions"][0]["version"], 0)
        self.config["owner"] = "bob"
        self.restart()
        self.assertEqual(self.post(vm="local", user="bob")["versions"][0]["version"], 0)
        self.post(vm="local", user="primary", status=404)

    def test_relay_proxy_session_and_muted_incident_lifecycle(self):
        from google_monitor import create

        # A separate synthetic relay database with the actual proxy and session
        # guard, delivery queue and incident transaction. No background workers.
        db = self.db.with_name("relay.db")
        reading = dict(ts=self.now, cpu=dict(pct=81))
        app = create(dict(owner="primary", audience="fixture", proxy="fixture"), db,
                     lambda view: reading, clock=lambda: self.now)
        app.testing = True
        client = app.test_client()
        token = "x"*43
        with closing(sqlite3.connect(db)) as conn, conn:
            conn.execute("INSERT INTO sessions VALUES(?,?,?)",
                         (hashlib.sha256(token.encode()).hexdigest(), "primary", self.now+60))
        headers = {"X-Monitor-Proxy": "fixture", "Authorization": "Bearer " + token}
        url = "/google/policy"
        self.assertEqual(client.get(url).status_code, 404)
        self.assertEqual(client.get(url, headers={"X-Monitor-Proxy": "fixture"}).status_code, 401)
        config = dict(policy.defaults(), rules={"cpu": dict(RULE, duration=0, recovery_duration=0)},
                      windows=[dict(start=self.now, end=self.now+30)])
        response = client.post(url, headers=headers, json=dict(op="save", vm="local", base=0, policy=config))
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.headers["Cache-Control"], "no-store")
        fleet = app.extensions["fleet"]
        fleet.tick()
        fleet.tick()
        with closing(sqlite3.connect(db)) as conn:
            self.assertEqual(conn.execute("""SELECT kind,resolved_at,outcome,due FROM fleet_incidents
                JOIN fleet_notice ON incident=id""").fetchall(), [("custom_cpu", None, "maintenance", self.now+30)])
        self.now += 10
        reading.update(ts=self.now, cpu=dict(pct=65))
        fleet.tick()
        with closing(sqlite3.connect(db)) as conn:
            self.assertEqual(conn.execute("""SELECT kind,resolved_at,outcome,due FROM fleet_incidents
                JOIN fleet_notice ON incident=id""").fetchall(), [("custom_cpu", self.now, "suppressed", None)])
        self.now += 50
        self.assertEqual(client.post(url, headers=headers, json=dict(op="read", vm="local")).status_code, 401)

    def test_validate_shape_limits_and_no_extra_actions(self):
        for fields in (dict(alias=3), dict(alias="a\nb"), dict(group="a"*33), dict(favorite=1),
                       dict(notifications="true"), dict(tags=["x", "X"]), dict(tags=["a,b"]),
                       dict(tags=[""]), dict(tags=["x"*25]), dict(command="fake"), dict(rules=[]),
                       dict(rules={"other": RULE}), dict(windows=[dict(start=self.now-2, end=self.now)]),
                       dict(windows=[dict(start=self.now, end=self.now+8*86400)]),
                       dict(windows=[dict(start=self.now, end=self.now+2)]*2)):
            self.post("save", base=0, policy={**policy.defaults(), **fields}, status=400)
        for changes in (dict(enabled=1), dict(severity="other"), dict(duration=True), dict(duration=-1),
                        dict(recovery_duration=86401), dict(threshold=0), dict(recovery=80),
                        dict(threshold=80.5), dict(action="fake")):
            self.post("save", base=0, policy=dict(policy.defaults(), rules={"cpu": {**RULE, **changes}}), status=400)
        self.post("save", base=True, policy=policy.defaults(), status=400)
        self.post("read", api_key="fixture", status=400)
        self.post("restart", status=400)
        self.post("save", policy=dict(policy.defaults(), alias="x"*16384), base=0, status=413)
        self.assertEqual(self.post()["versions"][0]["version"], 0)

    def test_maintenance_start_end_and_custom_incidents_during_suppression(self):
        start = self.now+10
        end = self.now+40
        windows = [dict(start=start, end=end)]
        self.save(windows=windows, notifications=False, rules={"cpu": RULE})
        self.assertFalse(self.summary()["maintenance"])
        self.sample(10, 81)
        self.assertEqual(self.summary()["maintenance_until"], end)
        self.sample(29, 80)
        self.assertTrue(self.summary()["maintenance"])
        self.sample(1, 84)
        self.assertEqual(self.checks, [("custom_cpu", True, "critical")])
        self.assertFalse(self.summary()["maintenance"])
        self.assertIsNone(self.summary()["maintenance_until"])
        self.save(1, windows=windows, alias="Changed")
        self.post("restore", base=2, version=1)
        self.assertFalse(self.summary()["maintenance"])

    def test_review_conflicts_retention_restore_and_unlink(self):
        self.assertEqual(len(self.save()), 1)
        self.save(alias="A", rules={"cpu": RULE})
        self.save(1, alias="B")
        self.post("save", base=1, policy=policy.defaults(), status=409)
        self.post("restore", base=1, version=0, status=409)
        versions = self.post("restore", base=2, version=1)["versions"]
        self.assertEqual([v["version"] for v in versions], [3, 2, 1, 0])
        self.assertEqual(versions[0]["restored_from"], 1)
        self.assertEqual(versions[0]["policy"], versions[2]["policy"])
        self.restart()
        self.assertEqual(self.post()["versions"], versions)
        self.post("restore", base=3, version=0)
        for i in range(4, 27):
            versions = self.save(i, alias=str(i), rules={"cpu": RULE})
        self.assertEqual(len(versions), policy.HISTORY)
        self.post("restore", base=27, version=1, status=404)
        with closing(sqlite3.connect(self.db)) as conn, conn:
            policy.forget(conn, "alice", VM)
            for table in ("fleet_policy_state", "fleet_policy_versions"):
                self.assertEqual(conn.execute(f"SELECT count(*) FROM {table}").fetchone()[0], 0)
        self.assertEqual(self.post()["versions"][0]["version"], 0)

    def test_duration_repeated_stale_recovery_and_restart(self):
        self.save(rules={"cpu": RULE})
        self.sample(0, 100, age=1)
        self.sample(10, 80)
        self.sample(30, 82, age=30)
        self.assertFalse(self.checks)
        self.sample(16, 84, age=46)
        self.sample(1, 84)
        self.restart()
        self.sample(29, 89)
        self.assertFalse(self.checks)
        self.sample(1, 91)
        self.sample(20, 98)
        self.sample(1, 65)
        self.sample(10, None)
        self.sample(10, 65)
        self.sample(20, 66)
        self.sample(5, 65)
        self.restart()
        self.sample(19, 42)
        self.assertEqual(self.checks, [("custom_cpu", True, "critical")])
        self.sample(1, 65)
        self.sample(1, 10)
        self.assertEqual(self.checks[-1], ("custom_cpu", False, "critical"))
        self.assertEqual(len(self.checks), 2)

    def test_missing_and_gapped_samples_reset_timer_without_false_recovery(self):
        self.save(rules={"cpu": RULE})
        self.sample(0, 100)
        self.evaluate(None)
        self.sample(31, 100)
        self.sample(46, 100)
        self.assertFalse(self.checks)
        self.sample(30, 99)
        self.sample(1, 10)
        self.evaluate(None)
        self.sample(25, 3)
        self.sample(50, 0, age=46)
        self.assertEqual(self.checks, [("custom_cpu", True, "critical")])

    def test_fixed_slots_retire_after_multiple_writes_even_when_offline(self):
        immediate = dict(RULE, duration=0, recovery_duration=0, severity="warning")
        rules = {"ram": immediate, "disk": immediate}
        self.save(rules=rules)
        self.sample(0, None, disks=[dict(pct=1), dict(pct=80)], ram=dict(pct=90))
        self.sample(1, None, disks=[], ram=None)
        self.assertCountEqual(self.checks, [("custom_ram", True, "warning"), ("custom_disk", True, "warning")])
        self.save(1, alias="Rename", rules=rules)
        self.evaluate(None)
        self.assertEqual(len(self.checks), 2)
        self.save(2, rules={"ram": dict(immediate, enabled=False)})
        self.post("restore", base=3, version=1)
        self.restart()
        self.evaluate(None)
        self.evaluate(None)
        self.assertCountEqual(self.checks[2:], [("custom_ram", False, "warning"), ("custom_disk", False, "warning")])
        self.sample(1, None, ram=dict(pct=80), disks=[dict(pct=89)])
        self.save(4, rules={"ram": dict(immediate, enabled=False)})
        self.evaluate(None)
        self.evaluate(None)
        self.assertEqual(len(self.checks), 8)
        self.assertCountEqual(self.checks[6:], self.checks[2:4])


if __name__ == "__main__":
    unittest.main()
