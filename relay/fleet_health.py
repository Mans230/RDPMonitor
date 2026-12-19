"""Account-scoped monitoring history. Only the evaluator writes sample state."""
from contextlib import closing
import json
import logging
import fleet_insights
import fleet_policy
import fleet_team
import vm_tools
import incident_delivery
import sqlite3
from threading import Thread
import time
from urllib.parse import urlsplit

from flask import abort, jsonify, request
import requests

from fleet_view import report

LOG = logging.getLogger(__name__)
SCHEMA = """
CREATE TABLE IF NOT EXISTS fleet_clock (id INTEGER PRIMARY KEY, evaluated INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS fleet_state (
 owner TEXT, vm TEXT, first_seen INTEGER, last_seen INTEGER, detail TEXT NOT NULL,
 PRIMARY KEY(owner,vm));
CREATE TABLE IF NOT EXISTS fleet_incidents (
 id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT NOT NULL, vm TEXT NOT NULL,
 kind TEXT NOT NULL, severity TEXT NOT NULL, title TEXT NOT NULL, opened_at INTEGER NOT NULL,
 acknowledged_at INTEGER, resolved_at INTEGER);
CREATE UNIQUE INDEX IF NOT EXISTS one_active ON fleet_incidents(owner,vm,kind)
 WHERE resolved_at IS NULL;
CREATE INDEX IF NOT EXISTS recent_incident ON fleet_incidents(owner,id);
CREATE TABLE IF NOT EXISTS fleet_events (
 id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT NOT NULL, vm TEXT NOT NULL,
 kind TEXT NOT NULL, title TEXT NOT NULL, at INTEGER NOT NULL);
CREATE INDEX IF NOT EXISTS recent_event ON fleet_events(owner,id);
"""


def forget(conn, owner, vm):
    fleet_insights.forget(conn, owner, vm)
    fleet_policy.forget(conn, owner, vm)
    fleet_team.forget(conn, owner, vm)
    vm_tools.forget(conn, owner, vm)
    for table in ("fleet_state", "fleet_incidents", "fleet_events"):
        conn.execute(f"DELETE FROM {table} WHERE owner=? AND vm=?", (owner, vm))


def event(conn, owner, vm, now, kind, title):
    conn.execute("INSERT INTO fleet_events(owner,vm,kind,title,at) VALUES (?,?,?,?,?)",
                 (owner, vm, kind, title, now))
    conn.execute("""DELETE FROM fleet_events WHERE owner=? AND id <=
        (SELECT id FROM fleet_events WHERE owner=? ORDER BY id DESC LIMIT 1 OFFSET 200)""",
                 (owner, owner))


def trim_closed(conn, owner):
    conn.execute("""DELETE FROM fleet_incidents WHERE owner=? AND resolved_at IS NOT NULL AND id <=
        (SELECT id FROM fleet_incidents WHERE owner=? AND resolved_at IS NOT NULL
         ORDER BY id DESC LIMIT 1 OFFSET 100)""", (owner, owner))


def observe(conn, owner, vm, row, now):
    prior = conn.execute("SELECT first_seen,last_seen,detail FROM fleet_state WHERE owner=? AND vm=?",
                         (owner, vm)).fetchone()
    first, last, raw = prior or (now, None, "{}")
    state = json.loads(raw)
    ts = row.get("ts") if row else None
    fresh = ts is not None and 0 <= now-ts <= 45 and (last is None or ts > last or last > now)
    if fresh:
        if last is None:
            event(conn, owner, vm, now, "connected", "First reading received")
        last = ts
    active = dict(conn.execute("""SELECT kind,id FROM fleet_incidents
        WHERE owner=? AND vm=? AND resolved_at IS NULL""", (owner, vm)))

    def check(kind, failed, title, severity="warning"):
        if failed and kind not in active:
            created = conn.execute("""INSERT INTO fleet_incidents(owner,vm,kind,severity,title,opened_at)
                         VALUES(?,?,?,?,?,?)""", (owner, vm, kind, severity, title, now))
            event(conn, owner, vm, now, "opened", title)
            active[kind] = created.lastrowid
            incident_delivery.enqueue(conn, owner, vm, active[kind], now, "opened")
        elif not failed and kind in active:
            conn.execute("UPDATE fleet_incidents SET resolved_at=? WHERE id=?", (now, active[kind]))
            event(conn, owner, vm, now, "resolved", "Resolved · " + title)
            trim_closed(conn, owner)
            incident_delivery.enqueue(conn, owner, vm, active.pop(kind), now, "resolved")

    vm_tools.observe(conn, owner, vm, row, now, check,
                     lambda kind, title: event(conn, owner, vm, now, kind, title))
    fleet_insights.observe(conn, owner, vm, row, now)
    fleet_policy.evaluate(conn, owner, vm, row, now, check)
    gap = now - (last if last is not None else first)
    if gap >= 90 or fresh:
        check("availability", gap >= 90,
              "Local sampler stopped reporting" if vm == "local" else "VM stopped reporting", "critical")
    if fresh:
        if row.get("uptime_s") is not None:
            boot = ts - row["uptime_s"]
            if "boot" in state and boot > state["boot"] + 30:
                event(conn, owner, vm, now, "restart", "Windows restart detected")
            state["boot"] = boot
        if row.get("sessions") is not None:
            count = len(row["sessions"])
            if "sessions" in state and count != state["sessions"]:
                event(conn, owner, vm, now, "sessions", f"Session count changed to {count}")
            state["sessions"] = count
        for key in ("cpu", "ram"):
            pct = row.get(key, {}).get("pct")
            state[key] = pct
            since = key + "_since"
            if pct is None or pct < 90:
                state.pop(since, None)
            elif not prior or prior[1] is None or ts - prior[1] > 45:
                state[since] = ts
            else:
                state.setdefault(since, ts)
            if pct is not None and (pct < 85 or (since in state and ts-state[since] >= 60)):
                check(key, pct >= 90, f"{key.upper()} usage at least 90%")
        disk = max((d["pct"] for d in row.get("disks", [])), default=None)
        state["disk"] = disk
        if disk is not None and (disk >= 90 or disk < 85):
            check("disk", disk >= 90, "Disk usage at least 90%")
        evidence = row.get("backup")
        state["backup"] = evidence
        if evidence:
            # A worker may replace its last failure file while an older success
            # remains. Only a strictly newer result establishes a recovery.
            success = evidence.get("last_success") or 0
            failure = evidence.get("last_failure") or 0
            if success > state.get("success", 0):
                state["success"] = success
                event(conn, owner, vm, success, "backup", "Backup succeeded")
            state["failure"] = max(failure, state.get("failure", 0))
            if state["failure"]:
                check("backup", state["failure"] >= state.get("success", 0), "Latest backup failed")
            drill = evidence.get("last_drill") or 0
            if drill > state.get("drill", 0):
                state["drill"] = drill
                check("drill", not evidence["drill_ok"], "Latest restore drill failed")
                if evidence["drill_ok"]:
                    event(conn, owner, vm, drill, "backup", "Restore drill passed")
    settings = fleet_policy.read(conn, owner, vm, now)
    policy = {k: settings.get(k) for k in ("alias", "group", "tags", "favorite", "notifications",
                                            "maintenance", "maintenance_until")}
    if fresh or not prior or policy != state.get("policy"):
        state["policy"] = policy
        conn.execute("INSERT OR REPLACE INTO fleet_state VALUES(?,?,?,?,?)",
                     (owner, vm, first, last, json.dumps(state, separators=(",", ":"))))


class Fleet:
    def __init__(self, database, config, clock, snapshot, push, allowed):
        self.allowed = allowed
        self.database, self.config, self.clock = database, config, clock
        self.snapshot, self.push = snapshot, push
        self.last_tick = None
        with closing(sqlite3.connect(database)) as conn, conn:
            fleet_insights.schema(conn)
            for owner, in conn.execute("SELECT owner FROM fleet_state WHERE vm='local' AND owner<>?",
                                       (config["owner"],)).fetchall():
                forget(conn, owner, "local")

    def tick(self):
        rows = self.snapshot()
        now = int(self.clock())
        with closing(sqlite3.connect(self.database)) as conn, conn:
            conn.execute("BEGIN IMMEDIATE")
            conn.execute("INSERT OR REPLACE INTO fleet_clock VALUES(1,?)", (now,))
            observe(conn, self.config["owner"], "local", rows.get("local"), now)
            for vm, owner in conn.execute("SELECT id,owner FROM machines"):
                if not self.allowed(self.config, owner):
                    continue
                observe(conn, owner, vm, rows.get(vm), now)
        self.last_tick = time.monotonic()

    def run(self):
        while True:
            try:
                self.tick()
            except Exception:
                LOG.error("Fleet evaluation failed. Retrying on next cycle.")
            time.sleep(10)

    def deliver(self):
        while True:
            try:
                incident_delivery.dispatch(self.database, self.config, self.clock, self.push)
            except Exception:
                LOG.error("Push delivery failed")
            time.sleep(5)

    def heartbeat(self):
        # A separate service must alert the operator when these pulses stop.
        url = self.config.get("health_heartbeat_url")
        if not url:
            return
        try:
            target = urlsplit(url) if isinstance(url, str) else None
            valid = (target and target.scheme == "https" and target.hostname and target.username is None
                     and target.port != 0 and not target.fragment)
        except ValueError:
            valid = False
        if not valid:
            LOG.error("Invalid heartbeat destination")
            return
        while True:
            if self.last_tick is not None and time.monotonic()-self.last_tick < 45:
                try:
                    with requests.post(url, data=b"", timeout=5, allow_redirects=False, stream=True) as response:
                        if not 200 <= response.status_code < 300:
                            LOG.warning("Heartbeat rejected")
                except requests.RequestException:
                    LOG.warning("Heartbeat unavailable")
            time.sleep(60)

    def start(self):
        for job in (self.run, self.deliver, self.heartbeat):
            Thread(target=job, daemon=True).start()


def install(app, config, database, account, clock, snapshot, push, allowed):
    with closing(sqlite3.connect(database)) as conn:
        conn.executescript(SCHEMA)
    vm_tools.install(app, config, database, account, clock)
    fleet_policy.install(app, config, database, account, clock)
    fleet_team.install(app, config, database, account, clock)
    incident_delivery.install(app, database, account, clock, event)
    fleet = Fleet(database, config, clock, snapshot, push, allowed)
    app.extensions["fleet"] = fleet

    @app.get("/google/health")
    def health():
        with closing(sqlite3.connect(database)) as conn:
            conn.execute("BEGIN")
            owner = account(conn)
            now = int(clock())
            evaluated = conn.execute("SELECT evaluated FROM fleet_clock WHERE id=1").fetchone()
            if not evaluated or not 0 <= now-evaluated[0] <= 45:
                # Do not attribute a stalled evaluator to every VM in the account.
                abort(503)
            data = report(conn, owner, now, config["owner"], push.available)
            data["teams_available"] = config.get("shared_accounts") is True
            return jsonify(data)

    @app.post("/google/ack")
    def acknowledge():
        value = request.headers.get("X-Incident-Id", "")
        with closing(sqlite3.connect(database)) as conn, conn:
            conn.execute("BEGIN IMMEDIATE")
            owner = account(conn)
            if not (value.isascii() and value.isdecimal() and len(value) <= 19 and 0 < int(value) < 2**63):
                abort(400)
            row = conn.execute("""SELECT vm,title,acknowledged_at FROM fleet_incidents
               WHERE owner=? AND id=? AND resolved_at IS NULL""", (owner, int(value))).fetchone()
            if not row:
                abort(404)
            if row[2] is None:
                now = int(clock())
                conn.execute("UPDATE fleet_incidents SET acknowledged_at=? WHERE id=?", (now, int(value)))
                event(conn, owner, row[0], now, "acknowledged", "Acknowledged · " + row[1])
        return "", 204
