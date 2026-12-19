"""Synthetic Flask clients and a temporary SQLite directory. No real accounts."""
from contextlib import closing
from pathlib import Path
import sqlite3
import tempfile
import unittest
from unittest.mock import patch

from flask import Flask, abort, request

import vm_planner as planner


A, B, C, D = (ch * 32 for ch in "abcd")
URL = "/google/planner"
PLAN = dict(vm=A, base=0, subscription=1200, storage=35, currency="USD",
            renewal=20000 * 86400, steps=["access", "copy"])


class PlannerTest(unittest.TestCase):
    def setUp(self):
        root = Path(__file__).resolve().parents[1]
        if "test-runtime" not in root.parts:
            root = root / "test-runtime"
            root.mkdir(exist_ok=True)
        tmp = tempfile.TemporaryDirectory(dir=root)
        self.addCleanup(tmp.cleanup)
        self.db = Path(tmp.name) / "fixture.db"
        self.now = 1800000001
        self.config = {"owner": "primary"}
        with closing(sqlite3.connect(self.db)) as conn, conn:
            conn.execute("CREATE TABLE machines(id TEXT PRIMARY KEY, owner TEXT)")
            conn.executemany("INSERT INTO machines VALUES(?,?)",
                             [(A, "alice"), (B, "alice"), (C, "alice"), (D, "bob")])
        self.start()

    def start(self):
        def account(conn):
            self.assertTrue(conn.in_transaction)
            user = request.headers.get("User")
            if user not in ("primary", "alice", "bob", "delegate"):
                abort(401)
            return user

        app = Flask(__name__)
        app.testing = True
        planner.install(app, self.config, self.db, account, lambda: self.now)
        self.client = app.test_client()

    def get(self, user="alice"):
        result = self.client.get(URL, headers={"User": user})
        self.assertEqual(result.status_code, 200)
        self.assertEqual(result.headers["Cache-Control"], "no-store")
        return result.json

    def save(self, user="alice", expect=200, **changes):
        result = self.client.post(URL, headers={"User": user}, json={**PLAN, **changes})
        self.assertEqual(result.status_code, expect, result.data[:200])
        if expect == 200:
            self.assertEqual(result.headers["Cache-Control"], "no-store")
            return result.json

    def test_account_scope_and_reserved_local(self):
        self.assertEqual(self.client.get(URL).status_code, 401)
        self.save(user="expired", expect=401)
        self.save()
        self.assertEqual(self.get("delegate")["machines"], [])
        self.assertEqual(self.get("bob")["totals"], {})
        for user in ("delegate", "bob", "primary"):
            self.save(user=user, expect=404)
        self.save(vm=D, expect=404)
        with closing(sqlite3.connect(self.db)) as conn, conn:
            conn.execute("INSERT INTO machines VALUES('local','alice')")
        self.save(vm="local", expect=404)
        self.assertEqual([m["vm"] for m in self.get()["machines"]], [A, B, C])
        self.save(user="primary", vm="local")
        self.config["owner"] = "bob"
        self.start()
        self.assertEqual(self.get("bob")["machines"][0]["version"], 0)
        self.save(user="primary", vm="local", expect=404)
        self.config["owner"] = "primary"
        self.start()
        self.assertEqual(self.get("primary")["totals"], {})

    def test_monthly_currency_totals_and_blank_vs_zero(self):
        first = self.save()
        self.assertIsNone(first["machines"][1]["subscription"])
        self.save(vm=B, subscription=None, storage=65)
        result = self.save(vm=C, currency="EUR", subscription=0, storage=0, renewal=None)
        self.assertEqual(result["totals"], {
            "USD": dict(subscription=1200, storage=100, total=1300),
            "EUR": dict(subscription=0, storage=0, total=0)})
        self.assertEqual(result["machines"][0]["renewal"], PLAN["renewal"])
        self.assertIsNone(result["machines"][2]["renewal"])
        self.save(vm=C, base=1, subscription=None, storage=None, currency="")
        self.assertEqual(set(self.get()["totals"]), {"USD"})
        self.save(vm=B, base=1, subscription=planner.MAX_AMOUNT, storage=planner.MAX_AMOUNT)
        self.assertEqual(self.get()["totals"]["USD"]["total"], planner.MAX_AMOUNT * 2 + 1235)

    def test_checks_conflict_restart_and_transaction_rollback(self):
        first = self.save()
        self.assertEqual(first["machines"][0]["steps"], {"access": self.now, "copy": self.now})
        self.start()
        self.assertEqual(self.get(), first)
        self.now += 60
        self.save(base=0, steps=[], expect=409)
        updated = self.save(base=1, steps=["copy", "verify"])
        self.assertEqual(updated["machines"][0]["steps"], {"copy": self.now-60, "verify": self.now})
        with patch.object(planner, "_report", side_effect=RuntimeError), self.assertRaises(RuntimeError):
            self.save(base=2, storage=90)
        self.assertEqual(self.get(), updated)
        with closing(sqlite3.connect(self.db)) as conn:
            planner.forget(conn, "alice", A)
            conn.rollback()
            self.assertEqual(self.get(), updated)
            planner.forget(conn, "bob", A)
            conn.commit()
            self.assertEqual(self.get(), updated)
            planner.forget(conn, "alice", A)
            conn.commit()
        self.assertEqual(self.get()["machines"][0]["version"], 0)

    def test_changed_ownership_never_inherits_a_plan(self):
        self.save()
        with closing(sqlite3.connect(self.db)) as conn, conn:
            conn.execute("UPDATE machines SET owner='bob' WHERE id=?", (A,))
        self.assertEqual(self.get()["totals"], {})
        self.assertEqual(self.get("bob")["totals"], {})
        self.save(expect=404)
        self.start()
        with closing(sqlite3.connect(self.db)) as conn:
            self.assertEqual(conn.execute("SELECT COUNT(*) FROM vm_plans").fetchone()[0], 0)

    def test_strict_shape_bounds_and_no_free_text(self):
        for change in (
                dict(vm=A.upper()), dict(vm=A+" "), dict(vm=[]), dict(owner="bob"), dict(base=True),
                dict(base=-1), dict(base=2**63), dict(storage=-1), dict(subscription=0.1),
                dict(storage=True), dict(subscription=planner.MAX_AMOUNT+1), dict(storage="0"),
                dict(currency="usd"), dict(currency=""), dict(currency="US\n"), dict(currency=1),
                dict(renewal=True), dict(renewal=-86400), dict(renewal=253402300800),
                dict(renewal=self.now), dict(renewal="2028-02-29"), dict(steps=["copy", "copy"]),
                dict(steps=[{}]), dict(steps={"access": 1}), dict(steps=["run"]), dict(steps=None),
                dict(steps=["verify"]*7), dict(command="invalid"), dict(question="unaccepted")):
            with self.subTest(change=change):
                self.save(expect=400, **change)
        headers = {"User": "alice"}
        for data, status in [(b"[]", 400), (b'{"vm":1,"vm":2}', 400), (b"{}", 400),
                             (b"\xff", 400), (b"["*1800, 400), (b"x"*2049, 413)]:
            response = self.client.post(URL, headers=headers, data=data, content_type="application/json")
            self.assertEqual(response.status_code, status)
        self.assertEqual(self.client.post(URL, headers=headers, data="{}").status_code, 415)
        self.assertEqual(self.client.get(URL+"?owner=bob", headers=headers).status_code, 400)
        self.assertEqual(self.client.get(URL, headers=headers, data="{}").status_code, 400)
        self.assertEqual(self.get()["totals"], {})


if __name__ == "__main__":
    unittest.main()
