"""Synthetic session fixtures only. No sampler, workers, providers or network."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
import hashlib
from pathlib import Path
import secrets
import sqlite3
import tempfile
import unittest
from unittest.mock import patch

import fleet_team
from google_monitor import create


class TeamTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory(dir=Path(__file__).parent)
        self.addCleanup(tmp.cleanup)
        self.db = Path(tmp.name) / "fixture.db"
        self.now = 1800000000
        self.config = dict(owner="subject-one", audience="fixture", proxy="fixture", shared_accounts=True)
        hostname = patch("socket.gethostname", return_value="Local fixture")
        hostname.start()
        self.addCleanup(hostname.stop)
        self.restart()
        self.owner = self.session("subject-one")
        self.member = self.session("subject-two")
        self.other = self.session("subject-three")
        self.vm, self.hidden = "a"*32, "b"*32
        self.publisher = self.session("subject-one", self.vm)
        self.session("subject-one", self.hidden)
        self.session("subject-three", "c"*32)
        with closing(sqlite3.connect(self.db)) as conn, conn:
            conn.execute("INSERT INTO fleet_clock VALUES(1,?)", (self.now,))
            for vm in (self.vm, self.hidden, "local"):
                conn.execute("INSERT INTO fleet_state VALUES(?,?,?,?,?)",
                             ("subject-one", vm, self.now, self.now, '{"cpu":21,"policy":{"alias":"private"}}'))
                conn.execute("""INSERT INTO fleet_incidents(owner,vm,kind,severity,title,opened_at)
                    VALUES('subject-one',?,'cpu','warning',?,?)""",
                             (vm, "private issue" if vm == self.hidden else "High CPU", self.now))

    def restart(self):
        self.app = create(self.config, self.db, lambda view: None, clock=lambda: self.now)
        self.app.testing = True

    def session(self, subject, vm=None):
        token = secrets.token_urlsafe(32)
        digest = hashlib.sha256(token.encode()).hexdigest()
        with closing(sqlite3.connect(self.db)) as conn, conn:
            if vm:
                conn.execute("INSERT INTO machines VALUES(?,?,?,?)", (vm, subject, "Fixture "+vm[0], digest))
            else:
                conn.execute("INSERT OR REPLACE INTO accounts VALUES(?,?)", (subject, "same@example.invalid"))
                conn.execute("INSERT INTO sessions VALUES(?,?,?)", (digest, subject, self.now + 3600))
        return {"X-Monitor-Proxy": "fixture", "Authorization": "Bearer " + token}

    def call(self, auth, expected=200, **body):
        client = self.app.test_client()
        result = (client.post("/google/team", headers=auth, json=body) if body
                  else client.get("/google/team", headers=auth))
        self.assertEqual(result.status_code, expected, result.data)
        self.assertEqual(result.headers["Cache-Control"], "no-store")
        for value in (b"subject-", b"@example.invalid", b"private", b"publisher", b"policy"):
            self.assertNotIn(value, result.data)
        return result.json

    def review(self, role="viewer", vm=None):
        code = self.call(self.member, action="code")
        response = self.call(self.owner, action="review", code=code["code"], vm=vm or self.vm, role=role)
        self.assertEqual(response["reference"], code["reference"])
        return response["review"]

    def grant(self, role="viewer", vm=None):
        self.call(self.owner, action="confirm", review=self.review(role, vm))
        return next(item["id"] for item in self.call(self.owner)["given"] if item["vm"] == (vm or self.vm))

    def test_responder_cannot_read_private_diagnostics_or_plans(self):
        self.grant("responder")
        with closing(sqlite3.connect(self.db)) as conn, conn:
            conn.execute("""INSERT INTO fleet_incidents(owner,vm,kind,severity,title,opened_at)
                VALUES('subject-one',?,'watch:private:down','critical','private label',?)""",
                         (self.vm, self.now))
        shared = self.call(self.member)
        self.assertIn("watchdog", [row["kind"] for row in shared["incidents"]])
        client = self.app.test_client()
        self.assertEqual(client.post("/google/tools", headers=self.member, json={"vm": self.vm}).status_code, 404)
        self.assertEqual(client.get("/google/planner", headers=self.member).json["machines"], [])
        plan = dict(vm=self.vm, base=0, subscription=100, storage=None, currency="USD", renewal=None, steps=[])
        self.assertEqual(client.post("/google/planner", headers=self.member, json=plan).status_code, 404)
        self.assertEqual(client.post("/google/planner", headers=self.owner, json=plan).status_code, 200)
        self.assertEqual(client.get("/google/planner", headers=self.member).json["totals"], {})
        self.assertEqual(client.post("/google/unlink", headers=self.publisher).status_code, 204)
        self.assertEqual(client.get("/google/planner", headers=self.owner).json["totals"], {})

    def test_one_use_bound_subject_vm_role_and_confirmation(self):
        code = self.call(self.member, action="code")["code"]
        self.assertNotIn(code.encode(), self.db.read_bytes())
        payload = dict(action="review", vm=self.vm, role="responder", code=code)
        self.call(self.other, 404, **payload)
        self.call(self.owner, 400, **payload, email="same@example.invalid")
        review = self.call(self.owner, **payload)["review"]
        self.call(self.owner, 410, **payload)
        self.assertEqual(self.call(self.member)["machines"], [])
        self.call(self.owner, 400, action="confirm", review=review, vm=self.hidden)
        self.call(self.owner, 400, action="confirm", review=review, role="viewer")
        self.call(self.other, 410, action="confirm", review=review)
        self.call(self.owner, action="confirm", review=review)
        self.call(self.owner, 410, action="confirm", review=review)
        self.restart()
        data = self.call(self.session("subject-two"))
        self.assertEqual([x["id"] for x in data["machines"]], [self.vm])
        self.assertEqual(data["machines"][0]["cpu"], 21)
        self.assertEqual(data["machines"][0]["role"], "responder")
        self.assertEqual([x["vm"] for x in data["incidents"]], [self.vm])
        self.assertFalse(data["owned"] or data["given"] or data["events"])
        self.assertFalse(self.call(self.other)["machines"])

    def test_no_delegation_or_implicit_owner_access(self):
        grant = self.grant()
        code = self.call(self.other, action="code")["code"]
        self.call(self.member, 404, action="review", code=code, vm=self.vm, role="viewer")
        self.call(self.member, 404, action="review", code=code, vm="local", role="viewer")
        self.call(self.member, 404, action="ack", grant=grant, incident=1)
        self.call(self.member, 404, action="revoke", grant=grant)
        self.call(self.member, 400, action="invite", grant=grant)
        client = self.app.test_client()
        self.assertFalse(client.get("/google/health", headers=self.member).json["machines"])
        self.assertEqual(client.get("/google/overview", headers={
            **self.member, "X-VM-Id": self.vm}).status_code, 404)
        self.assertEqual(client.post("/google/ack", headers={
            **self.member, "X-Incident-Id": "1"}).status_code, 404)

    def test_responder_ack_scope_idempotency_audit_and_revocation(self):
        grant = self.grant("responder")
        for value in [False, 0, "1", 2**63, 1.0, []]:
            self.call(self.member, 400, action="ack", grant=grant, incident=value)
        self.call(self.member, 404, action="ack", grant=grant, incident=2)
        self.call(self.other, 404, action="ack", grant=grant, incident=1)
        for _ in range(2):
            self.call(self.member, action="ack", grant=grant, incident=1)
        self.assertEqual(self.call(self.member)["incidents"][0]["acknowledged_at"], self.now)
        with closing(sqlite3.connect(self.db)) as conn, conn:
            conn.execute("UPDATE fleet_incidents SET resolved_at=? WHERE id=1", (self.now,))
        self.call(self.member, 404, action="ack", grant=grant, incident=1)
        self.call(self.owner, action="revoke", grant=grant)
        self.assertFalse(self.call(self.member)["machines"])
        self.call(self.member, 404, action="ack", grant=grant, incident=1)
        with closing(sqlite3.connect(self.db)) as conn:
            self.assertEqual(conn.execute("SELECT action,member,incident FROM team_audit ORDER BY id").fetchall(),
                [("grant","subject-two",None), ("ack","subject-two",1), ("revoke","subject-two",None)])
            self.assertEqual(conn.execute("SELECT count(*) FROM fleet_events WHERE kind='acknowledged'").fetchone()[0], 1)

    def test_unlink_and_owner_rotation(self):
        grant = self.grant("responder")
        self.grant(vm="local")
        self.assertEqual(self.app.test_client().post("/google/unlink", headers=self.publisher).status_code, 204)
        self.call(self.member, 404, action="ack", grant=grant, incident=1)
        self.assertEqual([m["id"] for m in self.call(self.member)["machines"]], ["local"])
        self.config["owner"] = "subject-three"
        self.restart()
        self.assertFalse(self.call(self.member)["machines"])
        with closing(sqlite3.connect(self.db)) as conn:
            for table in ("team_grants", "team_audit"):
                self.assertFalse(conn.execute("SELECT * FROM "+table).fetchall())

    def test_removed_owners_and_members_and_pending_reviews(self):
        review = self.review()
        self.config["team_subjects"] = ["subject-three"]
        self.call(self.owner, 410, action="confirm", review=review)
        self.call(self.member, 401)
        self.config["team_subjects"].append("subject-two")
        code = self.call(self.member, action="code")["code"]
        received = self.call(self.other, action="review", code=code, vm="c"*32, role="responder")
        self.call(self.other, action="confirm", review=received["review"])
        grant = self.call(self.member)["machines"][0]["grant"]
        with closing(sqlite3.connect(self.db)) as conn, conn:
            conn.execute("""INSERT INTO fleet_incidents(owner,vm,kind,severity,title,opened_at)
                VALUES('subject-three',?,'cpu','warning','CPU',?)""", ("c"*32, self.now))
        self.config["team_subjects"] = ["subject-two"]
        self.assertFalse(self.call(self.member)["machines"])
        self.call(self.member, 404, action="ack", grant=grant, incident=4)

    def test_revocation_prevents_open_ack_and_old_grant_replay(self):
        grant = self.grant("responder")
        self.call(self.owner, action="revoke", grant=grant)
        self.call(self.member, 404, action="ack", grant=grant, incident=1)
        self.restart()
        replacement = self.grant("viewer")
        self.assertNotEqual(grant, replacement)
        self.call(self.member, 404, action="ack", grant=grant, incident=1)
        self.call(self.member, 404, action="ack", grant=replacement, incident=1)
        self.assertIsNone(self.call(self.member)["incidents"][0]["acknowledged_at"])
        self.assertEqual(self.app.test_client().post("/google/snooze", headers=self.member,
            json={"id":1, "seconds":3600}).status_code, 404)

    def test_code_and_review_expiry_replacement_and_unlink(self):
        code = self.call(self.member, action="code")["code"]
        self.now += fleet_team.TTL
        self.call(self.owner, 410, action="review", code=code, vm=self.vm, role="viewer")
        review = self.review()
        self.now += fleet_team.TTL
        self.call(self.owner, 410, action="confirm", review=review)
        review = self.review()
        newer = self.review()
        self.call(self.owner, 410, action="confirm", review=review)
        self.assertEqual(self.app.test_client().post("/google/unlink", headers=self.publisher).status_code, 204)
        self.call(self.owner, 410, action="confirm", review=newer)

    def test_disabled_session_and_proxy(self):
        self.call({}, 404)
        self.call(self.publisher, 401)
        self.call(self.publisher, 401, action="code")
        self.grant()
        for disabled in (None, False, "true", 1):
            self.config["shared_accounts"] = disabled
            self.assertEqual(self.call(self.owner), {"enabled": False})
            self.call(self.owner, 404, action="code")
        self.config["shared_accounts"] = True
        self.now += 3600
        self.call(self.member, 401)
        self.call(self.owner, 401, action="code")

    def test_bounded_data_and_stalled_evaluator(self):
        grant = self.grant()
        with closing(sqlite3.connect(self.db)) as conn, conn:
            for _ in range(20):
                conn.execute("""INSERT INTO fleet_incidents(owner,vm,kind,severity,title,opened_at,resolved_at)
                    VALUES('subject-one',?,'cpu','warning','Past',?,?)""", (self.vm,self.now,self.now))
            conn.execute("UPDATE fleet_state SET last_seen=last_seen-50")
        data = self.call(self.member)
        self.assertEqual(len(data["incidents"]), fleet_team.PER_VM)
        self.assertIsNone(data["incidents"][0]["resolved_at"])
        self.assertIsNone(data["machines"][0]["cpu"])
        self.now += 46
        data = self.call(self.member)
        self.assertFalse(data["live"] or data["machines"] or data["incidents"])
        self.call(self.owner, action="revoke", grant=grant)

    def test_invalid_inputs_and_concurrent_redemption(self):
        code = self.call(self.member, action="code")["code"]
        payload = dict(action="review", code=code, vm=self.vm, role="viewer")
        for bad in (dict(vm=[]), dict(role="owner"), dict(code="a"), dict(code=123), dict(action={})):
            self.call(self.owner, 400, **{**payload, **bad})

        def redeem(_):
            return self.app.test_client().post("/google/team", json=payload, headers=self.owner).status_code
        with ThreadPoolExecutor(max_workers=2) as pool:
            self.assertEqual(sorted(pool.map(redeem, range(2))), [200, 410])

    def test_self_grant_duplicate_and_capacity(self):
        code = self.call(self.owner, action="code")["code"]
        self.call(self.owner, 410, action="review", code=code, vm=self.vm, role="viewer")
        self.grant()
        code = self.call(self.member, action="code")["code"]
        self.call(self.owner, 409, action="review", code=code, vm=self.vm, role="responder")
        review = self.review(vm="local")
        with patch.object(fleet_team, "MAX_RECEIVED", 1):
            self.call(self.owner, 429, action="confirm", review=review)
        with patch.object(fleet_team, "MAX_GIVEN", 1):
            self.call(self.owner, 429, action="confirm", review=review)
        self.assertEqual(len(self.call(self.member)["machines"]), 1)

    def test_atomic_ack_and_bounded_audit(self):
        grant = self.grant("responder")
        with patch("fleet_health.event", side_effect=RuntimeError("fixture")):
            with self.assertRaises(RuntimeError):
                self.call(self.member, action="ack", grant=grant, incident=1)
        self.assertIsNone(self.call(self.member)["incidents"][0]["acknowledged_at"])
        with closing(sqlite3.connect(self.db)) as conn, conn:
            self.assertEqual(conn.execute("SELECT action FROM team_audit").fetchall(), [("grant",)])
            conn.row_factory = sqlite3.Row
            row = conn.execute("SELECT * FROM team_grants").fetchone()
            for i in range(210):
                fleet_team._audit(conn, row, "ack", self.now, i+1)
            self.assertEqual(tuple(conn.execute("SELECT count(*),min(incident),max(incident) FROM team_audit")
                                   .fetchone()), (200, 11, 210))


if __name__ == "__main__":
    unittest.main()
