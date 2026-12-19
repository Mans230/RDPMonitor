"""Explicit Google subject grants for a single VM. No changes to owner routes."""
import base64
from contextlib import closing
import hashlib
import json
import re
import secrets
import socket
import sqlite3

from flask import abort, jsonify, request

import fleet_view

TTL = 300
MAX_GIVEN = 32
MAX_RECEIVED = 16
PER_VM = 12

SCHEMA = """
CREATE TABLE IF NOT EXISTS team_join (
 member TEXT PRIMARY KEY, digest TEXT UNIQUE, reference TEXT NOT NULL, expires INTEGER NOT NULL,
 review TEXT UNIQUE, owner TEXT, vm TEXT, role TEXT);
CREATE TABLE IF NOT EXISTS team_grants (
 id TEXT PRIMARY KEY, owner TEXT NOT NULL, vm TEXT NOT NULL, member TEXT NOT NULL,
 role TEXT NOT NULL CHECK(role IN ('viewer','responder')), reference TEXT NOT NULL,
 created INTEGER NOT NULL, UNIQUE(owner,vm,member));
CREATE INDEX IF NOT EXISTS team_received ON team_grants(member);
CREATE TABLE IF NOT EXISTS team_audit (
 id INTEGER PRIMARY KEY, owner TEXT NOT NULL, vm TEXT NOT NULL, member TEXT NOT NULL,
 reference TEXT NOT NULL, role TEXT NOT NULL, action TEXT NOT NULL, at INTEGER NOT NULL,
 incident INTEGER);
CREATE INDEX IF NOT EXISTS team_recent ON team_audit(owner,id);
CREATE INDEX IF NOT EXISTS team_issues ON fleet_incidents(owner,vm,id);
"""


def forget(conn, owner, vm):
    """Call within the same transaction as machine removal."""
    for table in ("team_join", "team_grants", "team_audit"):
        conn.execute(f"DELETE FROM {table} WHERE owner=? AND vm=?", (owner, vm))


def _name(conn, config, owner, vm):
    from machines import allowed
    if not allowed(config, owner):
        return None
    if vm == "local":
        return socket.gethostname() if owner == config["owner"] else None
    row = conn.execute("SELECT label FROM machines WHERE owner=? AND id=?", (owner, vm)).fetchone()
    return row[0] if row else None


def _audit(conn, grant, action, now, incident=None):
    owner = grant["owner"]
    conn.execute("""INSERT INTO team_audit(owner,vm,member,reference,role,action,at,incident)
        VALUES(?,?,?,?,?,?,?,?)""", (owner, grant["vm"], grant["member"], grant["reference"],
                                     grant["role"], action, now, incident))
    conn.execute("""DELETE FROM team_audit WHERE owner=? AND id <=
        (SELECT id FROM team_audit WHERE owner=? ORDER BY id DESC LIMIT 1 OFFSET 200)""",
                 (owner, owner))


def _directory(conn, actor, config, now):
    owned = [dict(id=vm, name=name) for vm, name in conn.execute(
        "SELECT id,label FROM machines WHERE owner=? ORDER BY label,id LIMIT 32", (actor,))]
    if actor == config["owner"]:
        owned.insert(0, dict(id="local", name=socket.gethostname()))
    ids = {vm["id"] for vm in owned}
    given = [dict(row) for row in conn.execute("""SELECT id,vm,role,reference FROM team_grants
        WHERE owner=? ORDER BY created DESC,id LIMIT ?""", (actor, MAX_GIVEN)) if row["vm"] in ids]
    tick = conn.execute("SELECT evaluated FROM fleet_clock WHERE id=1").fetchone()
    live = bool(tick and 0 <= now-tick[0] <= 45)
    shared, issues = [], []
    # Keep grant management usable when the evaluator is down. Never read a
    # whole owner's settings, timeline or unrelated machine state for a member.
    if live:
        for grant in conn.execute("""SELECT id,owner,vm,role,reference FROM team_grants
                WHERE member=? ORDER BY created DESC,id LIMIT ?""", (actor, MAX_RECEIVED)):
            owner, vm = grant["owner"], grant["vm"]
            name = _name(conn, config, owner, vm)
            if not name:
                continue
            first, last, raw = conn.execute("""SELECT first_seen,last_seen,detail FROM fleet_state
                WHERE owner=? AND vm=?""", (owner, vm)).fetchone() or (now, None, "{}")
            status = fleet_view.status(vm, first, last, now)
            detail = json.loads(raw) if status == "online" else {}
            count = conn.execute("""SELECT count(*) FROM fleet_incidents
                WHERE owner=? AND vm=? AND resolved_at IS NULL""", (owner, vm)).fetchone()[0]
            shared.append(dict(id=vm, name=name, status=status, last_seen=last, open_count=count,
                               cpu=detail.get("cpu"), ram=detail.get("ram"), disk=detail.get("disk"),
                               grant=grant["id"], role=grant["role"], reference=grant["reference"]))
            # Share the incident and its acknowledgement ID without exposing
            # the owner's local watch identifiers or application labels.
            issues.extend(dict(row) for row in conn.execute("""SELECT id,vm,
                CASE WHEN kind LIKE 'watch:%' THEN 'watchdog' ELSE kind END AS kind,severity,
                CASE WHEN kind LIKE 'watch:%' THEN 'Application or service watchdog alert' ELSE title END AS title,
                opened_at,acknowledged_at,resolved_at FROM fleet_incidents WHERE owner=? AND vm=?
                ORDER BY resolved_at IS NOT NULL,id DESC LIMIT ?""", (owner, vm, PER_VM)))
    return dict(enabled=True, now=now, live=live, owned=owned, given=given, machines=shared,
                incidents=issues, events=[])


def _token(body, field):
    value = body[field]
    if not isinstance(value, str) or not re.fullmatch("[0-9a-f]{32}", value):
        abort(400)
    return value


def _digest(code):
    return hashlib.sha256(code.encode("ascii")).hexdigest()


def _write(conn, actor, config, now, body):
    from machines import allowed
    if not isinstance(body, dict):
        abort(400)
    op = body.get("action")
    conn.execute("DELETE FROM team_join WHERE expires<=? OR expires>?", (now, now+TTL))
    if op == "code" and body.keys() == {"action"}:
        conn.execute("DELETE FROM team_join WHERE member=?", (actor,))
        if conn.execute("SELECT count(*) FROM team_join").fetchone()[0] >= 256:
            abort(429)
        code = base64.b32encode(secrets.token_bytes(10)).decode("ascii")
        reference = secrets.token_hex(4).upper()
        conn.execute("INSERT INTO team_join(member,digest,reference,expires) VALUES (?,?,?,?)",
                     (actor, _digest(code), reference, now+TTL))
        return dict(code=code, reference=reference, expires=now+TTL)
    if op == "review" and body.keys() == {"action", "code", "vm", "role"}:
        code, vm, role = body["code"], body["vm"], body["role"]
        if (not isinstance(code, str) or not re.fullmatch("[A-Z2-7]{16}", code)
                or role not in ("viewer", "responder")):
            abort(400)
        if vm != "local":
            _token(body, "vm")
        if not _name(conn, config, actor, vm):
            abort(404)
        row = conn.execute("SELECT member,reference,expires FROM team_join WHERE digest=?",
                           (_digest(code),)).fetchone()
        if not row or row["member"] == actor or not allowed(config, row["member"]):
            abort(410)
        if conn.execute("SELECT 1 FROM team_grants WHERE owner=? AND vm=? AND member=?",
                        (actor, vm, row["member"])).fetchone():
            abort(409)
        review = secrets.token_hex(16)
        conn.execute("""UPDATE team_join SET digest=NULL,review=?,owner=?,vm=?,role=?
                        WHERE member=?""", (review, actor, vm, role, row["member"]))
        return dict(review=review, reference=row["reference"], expires=row["expires"], vm=vm, role=role)
    if op == "confirm" and body.keys() == {"action", "review"}:
        row = conn.execute("SELECT * FROM team_join WHERE owner=? AND review=?",
                           (actor, _token(body, "review"))).fetchone()
        if not row or not allowed(config, row["member"]) or not _name(conn, config, actor, row["vm"]):
            abort(410)
        if (conn.execute("SELECT count(*) FROM team_grants WHERE owner=?", (actor,)).fetchone()[0] >= MAX_GIVEN
                or conn.execute("SELECT count(*) FROM team_grants WHERE member=?",
                                (row["member"],)).fetchone()[0] >= MAX_RECEIVED):
            abort(429)
        conn.execute("""INSERT INTO team_grants(id,owner,vm,member,role,reference,created)
            VALUES(?,?,?,?,?,?,?)""", (secrets.token_hex(16), actor, row["vm"], row["member"],
                                       row["role"], row["reference"], now))
        conn.execute("DELETE FROM team_join WHERE member=?", (row["member"],))
        _audit(conn, row, "grant", now)
        return dict(ok=True)
    if op == "revoke" and body.keys() == {"action", "grant"}:
        grant = conn.execute("SELECT * FROM team_grants WHERE id=? AND owner=?",
                             (_token(body, "grant"), actor)).fetchone()
        if not grant:
            abort(404)
        conn.execute("DELETE FROM team_grants WHERE id=?", (grant["id"],))
        _audit(conn, grant, "revoke", now)
        return dict(ok=True)
    if op == "ack" and body.keys() == {"action", "grant", "incident"}:
        incident = body["incident"]
        if type(incident) is not int or not 0 < incident < 2**63:
            abort(400)
        grant = conn.execute("""SELECT * FROM team_grants WHERE id=? AND member=?
            AND role='responder'""", (_token(body, "grant"), actor)).fetchone()
        if not grant or not _name(conn, config, grant["owner"], grant["vm"]):
            abort(404)
        owner, vm = grant["owner"], grant["vm"]
        issue = conn.execute("""SELECT title,acknowledged_at FROM fleet_incidents
            WHERE owner=? AND vm=? AND id=? AND resolved_at IS NULL""", (owner, vm, incident)).fetchone()
        if not issue:
            abort(404)
        if issue["acknowledged_at"] is None:
            from fleet_health import event
            conn.execute("UPDATE fleet_incidents SET acknowledged_at=? WHERE id=?", (now, incident))
            _audit(conn, grant, "ack", now, incident)
            event(conn, owner, vm, now, "acknowledged",
                  f"Team {grant['reference']} acknowledged · {issue['title']}")
        return dict(ok=True)
    abort(400)


def install(app, config, database, account, clock):
    with closing(sqlite3.connect(database)) as conn, conn:
        conn.executescript(SCHEMA)
        for table in ("team_join", "team_grants", "team_audit"):
            conn.execute(f"DELETE FROM {table} WHERE vm='local' AND owner<>?", (config["owner"],))
        if config.get("shared_accounts") is not True:
            conn.execute("DELETE FROM team_join")

    @app.route("/google/team", methods=["GET", "POST"])
    def team():
        write = request.method == "POST"
        body = request.get_json() if write else None
        with closing(sqlite3.connect(database)) as conn, conn:
            # Serialize grants, revocations and acknowledgements with unlink.
            conn.execute("BEGIN IMMEDIATE" if write else "BEGIN")
            actor = account(conn)
            if config.get("shared_accounts") is not True:
                if write:
                    abort(404)
                return jsonify(enabled=False)
            conn.row_factory = sqlite3.Row
            now = int(clock())
            if write:
                return jsonify(_write(conn, actor, config, now, body))
            return jsonify(_directory(conn, actor, config, now))
