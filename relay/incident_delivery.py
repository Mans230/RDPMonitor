"""One pending notification per incident. A newer transition supersedes the earlier one."""
from contextlib import closing
import logging
import sqlite3

from flask import abort, jsonify, request
import fleet_policy

LOG = logging.getLogger(__name__)


def install(app, database, account, clock, event):
    with closing(sqlite3.connect(database)) as conn:
        conn.executescript("""
        CREATE TABLE IF NOT EXISTS fleet_notice(
            incident INTEGER PRIMARY KEY, transition TEXT NOT NULL, outcome TEXT NOT NULL,
            due INTEGER, muted_until INTEGER);
        CREATE INDEX IF NOT EXISTS fleet_due ON fleet_notice(due) WHERE due IS NOT NULL;
        CREATE TRIGGER IF NOT EXISTS forget_notice AFTER DELETE ON fleet_incidents
        BEGIN DELETE FROM fleet_notice WHERE incident=OLD.id; END;
        """)

    @app.post("/google/snooze")
    def snooze():
        with closing(sqlite3.connect(database)) as conn, conn:
            conn.execute("BEGIN IMMEDIATE")
            owner = account(conn)
            data = request.get_json()
            if not isinstance(data, dict) or set(data) != {"id", "seconds"}:
                abort(400)
            key, seconds = data["id"], data["seconds"]
            if (type(key) is not int or not 0 < key < 2**63 or type(seconds) is not int
                    or seconds not in (0, 3600, 14400, 86400)):
                abort(400)
            issue = conn.execute("""SELECT vm,title FROM fleet_incidents
                WHERE owner=? AND id=? AND resolved_at IS NULL""", (owner, key)).fetchone()
            if not issue:
                abort(404)
            now = int(clock())
            until = now + seconds if seconds else None
            if seconds:
                conn.execute("INSERT OR REPLACE INTO fleet_notice VALUES(?, 'opened','snoozed',?,?)",
                             (key, until, until))
            else:
                changed = conn.execute("""UPDATE fleet_notice SET due=NULL,muted_until=NULL,outcome='resumed'
                    WHERE incident=? AND muted_until>?""", (key, now))
                if not changed.rowcount:
                    return jsonify(muted_until=None)
            label = f"Snoozed {seconds//3600}h" if seconds else "Alerts resumed"
            event(conn, owner, issue[0], now, "snooze", label + " · " + issue[1])
            return jsonify(muted_until=until)


def enqueue(conn, owner, vm, key, now, transition):
    settings = fleet_policy.read(conn, owner, vm, now)
    prior = conn.execute("SELECT muted_until FROM fleet_notice WHERE incident=?", (key,)).fetchone()
    muted = prior and prior[0] and prior[0] > now
    due, outcome = now, "pending"
    if muted or not settings["notifications"] or settings["maintenance"]:
        due, outcome = None, "suppressed"
        if transition == "opened" and settings["notifications"] and settings["maintenance"]:
            due, outcome = settings["maintenance_until"], "maintenance"
    conn.execute("INSERT OR REPLACE INTO fleet_notice VALUES(?,?,?,?,NULL)",
                 (key, transition, outcome, due))


def dispatch(database, config, clock, push):
    """Single relay worker. Recheck ownership, snoozes and policies before sending."""
    from machines import allowed
    now = int(clock())
    with closing(sqlite3.connect(database)) as conn:
        batches = {}
        with conn:
            conn.execute("BEGIN IMMEDIATE")
            rows = conn.execute("""SELECT i.owner,i.vm,i.id,n.transition,n.due,n.outcome
                FROM fleet_notice n JOIN fleet_incidents i ON i.id=n.incident
                WHERE n.due<=? ORDER BY n.due,i.id LIMIT 256""", (now,)).fetchall()
            for owner, vm, key, kind, due, old in rows:
                policy = fleet_policy.read(conn, owner, vm, now)
                retry = None
                if not allowed(config, owner):
                    outcome = "suppressed"
                elif not policy["notifications"]:
                    outcome = "suppressed"
                elif policy["maintenance"]:
                    outcome = "maintenance" if kind == "opened" else "suppressed"
                    if kind == "opened":
                        retry = policy["maintenance_until"]
                elif now - due > 300 and old != "snoozed":
                    outcome = "expired"
                elif not push.available:
                    outcome = "unconfigured"
                else:
                    outcome, retry = "sending", now + 60
                    batches.setdefault((owner, kind), []).append(key)
                conn.execute("""UPDATE fleet_notice SET outcome=?,due=?,muted_until=NULL
                    WHERE incident=?""", (outcome, retry, key))
        for (owner, kind), keys in batches.items():
            try:
                result = push.send(owner, kind)
            except Exception:
                LOG.warning("Push dispatch failed")
                result = "failed"
            with conn:
                conn.executemany("""UPDATE fleet_notice SET outcome=?,due=NULL
                    WHERE incident=? AND transition=? AND outcome='sending'""",
                                 [(result or "failed", key, kind) for key in keys])
