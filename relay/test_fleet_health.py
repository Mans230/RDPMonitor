"""Synthetic Flask clients and controlled clocks. No monitor, Windows tasks or network."""
from contextlib import closing
import hashlib
from pathlib import Path
import secrets
import sqlite3
import tempfile
import unittest
from unittest.mock import Mock, patch
import incident_delivery
import extra_readings

import fleet_health
import desktop_health
from google_monitor import create


class FleetTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.database = Path(tmp.name) / "fixture.db"
        self.now = 1800000000
        self.config = dict(owner="primary", audience="fixture", proxy="fixture", shared_accounts=True)
        self.local = None
        self.restart()
        self.owner = self.session("primary")
        self.other = self.session("second")
        self.publisher = self.session("second", publisher=True)

    def restart(self):
        app = create(self.config, self.database, lambda view: self.local, clock=lambda: self.now)
        app.testing = True
        self.client = app.test_client()
        self.fleet = app.extensions["fleet"]

    def session(self, owner, publisher=False):
        token = secrets.token_urlsafe(32)
        digest = hashlib.sha256(token.encode()).hexdigest()
        with closing(sqlite3.connect(self.database)) as conn, conn:
            if publisher:
                conn.execute("INSERT INTO machines VALUES(?,?,?,?)", ("a"*32, owner, "Test VM", digest))
            else:
                conn.execute("INSERT INTO sessions VALUES(?,?,?)", (digest, owner, self.now + 86400))
        return {"X-Monitor-Proxy": "fixture", "Authorization": "Bearer " + token}

    def health(self, auth):
        response = self.client.get("/google/health", headers=auth)
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.headers["Cache-Control"], "no-store")
        self.assertNotIn(b"primary", response.data)
        self.assertNotIn(b"second", response.data)
        return response.json

    def publish(self, **kw):
        body = dict(ts=self.now, total=100, used=22, cpu=8, disks=[], uptime=400, count=1)
        return self.client.post("/google/publish", headers=self.publisher, json={**body, **kw}).status_code

    def ack(self, auth, incident):
        return self.client.post("/google/ack", headers={**auth, "X-Incident-Id": str(incident)}).status_code

    def tools(self, auth=None, **changes):
        return self.client.post("/google/tools", headers=auth or self.other,
                                json={"vm": "a"*32, **changes})

    def frame(self, status="stopped"):
        item = dict(id="worker", label="Worker", type="service", status=status,
                    uptime_s=None, cpu=None, memory_mb=None, exits=0, growth=False, over_budget=False)
        inventory = dict(at=self.now, software={"Git": "2.50"}, other=0, pending=2,
                         reboot=False, disk="healthy", disk_c=None, zone_c=None, certs=[])
        return dict(at=self.now, watchdog=dict(at=self.now, items=[item]), inventory=inventory,
                    rdp=dict(ts=self.now, active=["c"*16], disconnected=[]))

    def test_publisher_to_owner_only_tools_and_history(self):
        collector = extra_readings.Collector()
        collector.latest = self.frame()
        body = {"ts": self.now}
        collector.attach(body)
        self.assertIn("diagnostics", body)
        self.assertEqual(self.publish(**body), 204)
        self.now += 2
        self.assertEqual(self.publish(), 204)
        self.fleet.tick()
        response = self.tools()
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.headers["Cache-Control"], "no-store")
        self.assertEqual(response.json["inventory"]["pending"], 2)
        self.assertEqual(response.json["watchdog"]["items"][0]["id"], "worker")
        self.assertEqual(response.json["history"]["sessions"]["peak"], 1)
        self.assertNotIn(b"cccccccccccccccc", response.data)
        self.assertEqual(self.tools(self.owner).status_code, 404)
        self.assertEqual(self.tools(vm="local").status_code, 404)
        self.assertEqual(self.tools(self.publisher).status_code, 401)
        self.assertEqual(self.tools(at=True).status_code, 400)
        self.assertEqual(self.tools(at=self.now+1).status_code, 400)
        self.assertEqual(self.tools(extra=True).status_code, 400)
        headers = {**self.other, "X-VM-Id": "a"*32}
        view = self.client.get("/google/overview", headers=headers)
        self.assertEqual(view.status_code, 200)
        for key in ("diagnostics", "extra", "watchdog", "inventory", "rdp"):
            self.assertNotIn(key, view.json)
        self.restart()
        self.assertEqual(self.tools(at=self.now).json["history"]["snapshot"]["cpu"], 8)
        self.assertEqual(self.client.post("/google/unlink", headers=self.publisher).status_code, 204)
        self.assertEqual(self.tools().status_code, 404)
        with closing(sqlite3.connect(self.database)) as conn:
            for table in ("vm_tools", "vm_history_state", "vm_history_points", "vm_history_hours"):
                self.assertFalse(conn.execute(f"SELECT 1 FROM {table} WHERE owner='second'").fetchall())

    def test_cached_watch_and_inventory_only_new_evidence_resolves(self):
        first = self.frame()
        self.assertEqual(self.publish(diagnostics=first), 204)
        self.fleet.tick()
        self.now += 10
        later = dict(first, at=self.now, recovery={"history": [
            dict(id="worker", at=self.now, result="requested")]})
        self.assertEqual(self.publish(diagnostics=later), 204)
        self.fleet.tick()
        self.assertEqual(self.tools().json["watchdog"]["recovery"], later["recovery"])
        self.now += 10
        old = self.frame("running")
        old["inventory"].update(at=self.now-30, pending=0)
        old["watchdog"]["at"] = self.now-100
        self.assertEqual(self.publish(diagnostics=old), 400)
        old["watchdog"]["at"] = self.now-30
        self.assertEqual(self.publish(diagnostics=old), 204)
        self.fleet.tick()
        self.assertEqual(self.tools().json["inventory"]["pending"], 2)
        self.assertEqual(self.health(self.other)["machines"][0]["open_count"], 2)
        self.now += 10
        fresh = self.frame("running")
        fresh["inventory"]["pending"] = 0
        self.assertEqual(self.publish(diagnostics=fresh), 204)
        self.fleet.tick()
        self.assertEqual(self.health(self.other)["machines"][0]["open_count"], 0)

    def test_inventory_recovers_version_baseline_after_unavailable_scan(self):
        for software in ({"Git": "2.50"}, None, {"Git": "2.51"}):
            frame = self.frame("running")
            frame["inventory"].update(software=software, other=None if software is None else 0)
            self.assertEqual(self.publish(diagnostics=frame), 204)
            self.fleet.tick()
            self.assertEqual(self.tools().json["inventory"]["software"], software)
            self.now += 10
        changes = [r["title"] for r in self.health(self.other)["events"] if r["kind"] == "inventory_software"]
        self.assertEqual(changes, ["Git version changed from 2.50 to 2.51"])

    def test_memory_budget_recovery_requires_positive_evidence(self):
        for over, extra, expected in ((True, {}, 1), (False, {}, 1), (False, {"budget_checked": True}, 0)):
            frame = self.frame("running")
            frame.pop("inventory")
            frame["watchdog"]["items"][0].update(memory_mb=250 if over else 100, over_budget=over, **extra)
            self.assertEqual(self.publish(diagnostics=frame), 204)
            self.fleet.tick()
            self.assertEqual(self.health(self.other)["machines"][0]["open_count"], expected)
            self.now += 10

    def test_optional_frame_limits_and_invalid_sections(self):
        collector = extra_readings.Collector()
        collector.latest = self.frame()
        full = {"ts": self.now, "padding": "x"*16330}
        collector.attach(full)
        self.assertNotIn("diagnostics", full)
        bad = self.frame()
        bad["watchdog"]["items"][0]["command"] = "invalid"
        self.assertEqual(self.publish(diagnostics=bad), 400)
        self.assertEqual(self.publish(diagnostics=dict(at=self.now, recovery=dict(history=[]))), 400)
        self.assertEqual(self.publish(), 204)
        self.fleet.tick()
        self.assertIsNone(self.tools().json["watchdog"])
        self.assertEqual(self.tools().json["history"]["snapshot"]["ram"], 22)

    def test_outage_restart_ack_recovery_and_unlink(self):
        self.fleet.tick()
        self.assertEqual(self.health(self.other)["machines"][0]["status"], "waiting")
        self.assertEqual(self.publish(), 204)
        self.fleet.tick()
        self.now += 46
        self.fleet.tick()
        report = self.health(self.other)
        self.assertEqual(report["machines"][0]["status"], "stale")
        self.assertIsNone(report["machines"][0]["cpu"])
        self.assertFalse(report["incidents"])
        self.now += 44
        self.fleet.tick()
        self.assertEqual(self.health(self.owner)["machines"][0]["status"], "stale")
        report = self.health(self.other)
        self.assertEqual(report["machines"][0]["status"], "offline")
        self.assertEqual(report["machines"][0]["open_count"], 1)
        incident = report["incidents"][0]["id"]
        self.assertEqual(self.ack(self.owner, incident), 404)
        self.assertEqual(self.ack(self.other, incident), 204)
        self.assertEqual(self.ack(self.other, incident), 204)
        self.restart()
        self.fleet.tick()
        report = self.health(self.other)
        self.assertEqual(len(report["incidents"]), 1)
        self.assertEqual(report["incidents"][0]["acknowledged_at"], self.now)
        self.assertEqual([x["kind"] for x in report["events"]].count("acknowledged"), 1)
        self.now += 2
        self.assertEqual(self.publish(uptime=5, count=3), 204)
        self.fleet.tick()
        self.fleet.tick()
        report = self.health(self.other)
        self.assertEqual(report["machines"][0]["open_count"], 0)
        self.assertEqual(report["incidents"][0]["resolved_at"], self.now)
        self.assertEqual(self.ack(self.other, incident), 404)
        kinds = [x["kind"] for x in report["events"]]
        self.assertEqual(kinds.count("resolved"), 1)
        self.assertIn("restart", kinds)
        self.assertIn("sessions", kinds)
        self.assertEqual(self.client.post("/google/unlink", headers=self.publisher).status_code, 204)
        for key in ("machines", "incidents", "events"):
            self.assertEqual(self.health(self.other)[key], [])

    def test_no_reading_or_missing_disk_is_not_recovery(self):
        self.assertEqual(self.publish(disks=[dict(mount="C", total=100, free=3)]), 204)
        self.fleet.tick()
        self.now += 15
        self.assertEqual(self.publish(), 204)
        self.fleet.tick()
        report = self.health(self.other)
        self.assertIsNone(report["machines"][0]["disk"])
        self.assertIsNone(report["incidents"][0]["resolved_at"])
        self.now += 90
        self.fleet.tick()
        self.assertEqual(self.health(self.other)["machines"][0]["open_count"], 2)

    def test_resource_persistence_recovery_and_push_batch(self):
        push = Mock(available=True)
        push.send.return_value = "accepted"
        for i in range(7):
            self.local = dict(ts=self.now, cpu=dict(pct=93), ram=dict(pct=95))
            self.fleet.tick()
            self.now += 10
        incident_delivery.dispatch(self.database, self.config, lambda: self.now, push)
        push.send.assert_called_once_with("primary", "opened")
        self.assertEqual(self.health(self.owner)["incidents"][0]["delivery"], "accepted")
        for pct, expected in ((88, 2), (84, 0)):
            self.local = dict(ts=self.now, cpu=dict(pct=pct), ram=dict(pct=pct))
            self.fleet.tick()
            self.assertEqual(self.health(self.owner)["machines"][0]["open_count"], expected)
            self.now += 1
        incident_delivery.dispatch(self.database, self.config, lambda: self.now, push)
        push.send.assert_called_with("primary", "resolved")

    def test_snooze_persists_and_expires_once(self):
        self.local = dict(ts=self.now, disks=[dict(pct=98)])
        self.fleet.tick()
        key = self.health(self.owner)["incidents"][0]["id"]
        def snooze(auth, seconds):
            return self.client.post("/google/snooze", headers=auth, json=dict(id=key, seconds=seconds))
        self.assertEqual(snooze(self.other, 3600).status_code, 404)
        self.assertEqual(snooze(self.owner, 1).status_code, 400)
        self.assertEqual(snooze(self.owner, 3600).json["muted_until"], self.now + 3600)
        self.restart()
        push = Mock(available=True)
        push.send.return_value = "accepted"
        for offset in (0, 3599, 1, 1):
            self.now += offset
            incident_delivery.dispatch(self.database, self.config, lambda: self.now, push)
            if offset != 1:
                push.send.assert_not_called()
        push.send.assert_called_once_with("primary", "opened")
        self.assertEqual(snooze(self.owner, 14400).status_code, 200)
        self.local = dict(ts=self.now, disks=[dict(pct=22)])
        self.fleet.tick()
        incident_delivery.dispatch(self.database, self.config, lambda: self.now, push)
        self.assertEqual([call.args for call in push.send.call_args_list],
                         [("primary", "opened"), ("second", "opened")])
        record = self.health(self.owner)["incidents"][0]
        self.assertEqual(record["delivery"], "suppressed")
        self.assertEqual(record["resolved_at"], self.now)

    def test_backup_evidence_is_separate_from_drills(self):
        bad = dict(last_failure=self.now+900, last_drill=None, drill_ok=None, last_success=None)
        self.assertEqual(self.publish(backup=bad), 400)
        evidence = dict(last_success=self.now-500, last_failure=self.now-100,
                        last_drill=self.now-400, drill_ok=False)
        self.assertEqual(self.publish(backup=evidence), 204)
        self.fleet.tick()
        report = self.health(self.other)
        self.assertEqual(report["machines"][0]["backup"], evidence)
        self.assertEqual({i["kind"] for i in report["incidents"]}, {"drill", "backup"})
        self.now += 5
        self.assertEqual(self.publish(backup=dict(evidence, last_failure=None)), 204)
        self.fleet.tick()
        self.assertEqual(self.health(self.other)["machines"][0]["open_count"], 2)
        self.now += 5
        self.assertEqual(self.publish(backup=dict(evidence, last_success=self.now)), 204)
        self.fleet.tick()
        self.assertEqual(self.health(self.other)["machines"][0]["open_count"], 1)

    def test_maintenance_and_rules_feed_both_views_and_suppress_delivery(self):
        import fleet_policy
        rule = dict(threshold=55, duration=0, recovery=45, recovery_duration=0, enabled=True, severity="critical")
        settings = dict(fleet_policy.defaults(), alias="Office", group="Work", favorite=True,
                        windows=[dict(start=self.now, end=self.now+30)], rules=dict(cpu=rule))
        write = dict(op="save", base=0, vm="local", policy=settings)
        self.assertEqual(self.client.post("/google/policy", headers=self.other, json=write).status_code, 404)
        self.assertEqual(self.client.post("/google/policy", headers=self.owner, json=write).status_code, 200)
        self.local = dict(ts=self.now, cpu=dict(pct=65), ram=dict(pct=20), disks=[dict(pct=15)])
        self.fleet.tick()
        data = self.health(self.owner)
        self.assertEqual(data["incidents"][0]["kind"], "custom_cpu")
        self.assertEqual(data["incidents"][0]["delivery"], "maintenance")
        self.assertEqual(data["machines"][0]["insights"]["score"], 80)
        self.assertEqual(desktop_health.tables(data)["Fleet"]["local"][0], "Office")
        self.assertEqual(desktop_health.tables(data)["Health"]["local"][1], "80/100")
        push = Mock(available=True)
        push.send.return_value = "accepted"
        incident_delivery.dispatch(self.database, self.config, lambda: self.now, push)
        push.send.assert_not_called()
        self.now += 30
        self.local["ts"] = self.now
        self.fleet.tick()
        incident_delivery.dispatch(self.database, self.config, lambda: self.now, push)
        push.send.assert_called_once_with("primary", "opened")
        self.assertFalse(self.health(self.owner)["machines"][0]["policy"]["maintenance"])
        restore = dict(op="restore", vm="local", base=1, version=0)
        self.assertEqual(self.client.post("/google/policy", headers=self.owner, json=restore).status_code, 200)
        self.fleet.tick()
        self.assertEqual(self.health(self.owner)["machines"][0]["open_count"], 0)

    def test_personal_team_allowlist_restricts_existing_sessions(self):
        self.config["team_subjects"] = ["second"]
        self.fleet.tick()
        self.assertTrue(self.health(self.other)["teams_available"])
        self.config["team_subjects"] = []
        for url in ("team", "machines", "health", "policy"):
            self.assertEqual(self.client.get("/google/" + url, headers=self.other).status_code, 401)
        self.assertEqual(self.health(self.owner)["machines"][0]["id"], "local")

    def test_expiry_proxy_and_input_contract(self):
        for path, method in (("health", "GET"), ("ack", "POST"), ("push", "POST"), ("push", "DELETE")):
            url = "/google/" + path
            self.assertEqual(self.client.open(url, method=method).status_code, 404)
            self.assertEqual(self.client.open(url, method=method, headers=self.publisher).status_code, 401)
        for value in ("", "0", "-2", "1.5", "9"*20):
            self.assertEqual(self.ack(self.owner, value), 400)
        self.now += 86400
        self.assertEqual(self.client.get("/google/health", headers=self.owner).status_code, 401)
        self.assertEqual(self.ack(self.owner, 1), 401)

    def test_stalled_evaluator_cannot_report_a_fleet_outage(self):
        self.fleet.tick()
        self.now += 46
        self.assertEqual(self.client.get("/google/health", headers=self.owner).status_code, 503)
        self.fleet.tick()
        self.assertFalse(self.health(self.owner)["incidents"])

    def test_desktop_view_is_read_only_scoped_and_hides_stale_values(self):
        missing = self.database.with_name("absent.db")
        with self.assertRaises(sqlite3.OperationalError):
            desktop_health.snapshot(missing, self.now)
        self.assertFalse(missing.exists())
        self.local = dict(ts=self.now, cpu=dict(pct=0), ram=dict(pct=12))
        self.fleet.tick()
        before = self.database.read_bytes()
        data, evaluated = desktop_health.snapshot(self.database, self.now)
        self.assertEqual(evaluated, self.now)
        rows = desktop_health.tables(data)
        self.assertEqual(list(rows["Fleet"]), ["local"])
        self.assertEqual(rows["Fleet"]["local"][2], "0%")
        self.assertEqual(rows["Backups"]["local"][-1], "Unknown")
        delayed, _ = desktop_health.snapshot(self.database, self.now + 50)
        self.assertEqual(desktop_health.tables(delayed)["Fleet"]["local"][2], "—")
        self.assertEqual(before, self.database.read_bytes())

    def test_retention_and_owner_rotation(self):
        for i in range(210):
            self.local = dict(ts=self.now, disks=[dict(pct=95 if i % 2 == 0 else 45)])
            self.fleet.tick()
            self.now += 1
        report = self.health(self.owner)
        self.assertEqual(len(report["incidents"]), 100)
        self.assertEqual(len(report["events"]), 200)
        self.config["owner"] = "new"
        self.restart()
        self.assertFalse(self.health(self.owner)["events"])
        self.assertFalse(self.health(self.session("new"))["incidents"])

    def test_external_pulse_is_opt_in_and_stops_on_stalled_evaluator(self):
        with patch("fleet_health.requests.post") as post:
            self.fleet.heartbeat()
            self.config["health_heartbeat_url"] = "http://example.invalid"
            with self.assertLogs("fleet_health", level="ERROR"):
                self.fleet.heartbeat()
            post.assert_not_called()
            self.config["health_heartbeat_url"] = "https://example.invalid/pulse"
            with patch("fleet_health.time.sleep", side_effect=InterruptedError):
                with self.assertRaises(InterruptedError):
                    self.fleet.heartbeat()
                post.assert_not_called()
                self.fleet.tick()
                post.return_value.__enter__.return_value.status_code = 204
                with self.assertRaises(InterruptedError):
                    self.fleet.heartbeat()
                post.assert_called_once_with("https://example.invalid/pulse", data=b"", timeout=5,
                                             allow_redirects=False, stream=True)
