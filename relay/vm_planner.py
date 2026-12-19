"""Private, owner-scoped monthly estimates and manual recovery checks."""
from contextlib import closing
import json
import re
import sqlite3

from flask import abort, jsonify, request


STEPS = frozenset({"contacts", "access", "copy", "target", "verify", "handover"})
MAX_AMOUNT = 99_999_999_999  # hundredths per month
DAY = 86400
SCHEMA = """
CREATE TABLE IF NOT EXISTS vm_plans (
 owner TEXT NOT NULL, vm TEXT NOT NULL, version INTEGER NOT NULL,
 currency TEXT NOT NULL, subscription INTEGER, storage INTEGER, renewal INTEGER,
 steps TEXT NOT NULL, PRIMARY KEY(owner,vm));
"""


def forget(conn, owner, vm):
    """Participate in the caller's unlink transaction."""
    conn.execute("DELETE FROM vm_plans WHERE owner=? AND vm=?", (owner, vm))


def _unique(pairs):
    result = dict(pairs)
    if len(result) != len(pairs):
        abort(400)
    return result


def _integer(value, maximum):
    if type(value) is not int or not 0 <= value <= maximum:
        abort(400)
    return value


def _request():
    if request.content_length is None or request.content_length > 2048:
        abort(413)
    if request.mimetype != "application/json":
        abort(415)
    try:
        body = json.loads(request.get_data(cache=False).decode("utf-8"), object_pairs_hook=_unique)
    except (ValueError, RecursionError):
        abort(400)
    if type(body) is not dict or body.keys() != {
            "vm", "base", "currency", "subscription", "storage", "renewal", "steps"}:
        abort(400)
    vm = body["vm"]
    if not isinstance(vm, str) or not re.fullmatch("local|[0-9a-f]{32}", vm):
        abort(400)
    _integer(body["base"], 2**63 - 2)
    currency = body["currency"]
    if not isinstance(currency, str) or (currency and not re.fullmatch("[A-Z]{3}", currency)):
        abort(400)
    for field in ("subscription", "storage"):
        if body[field] is not None:
            _integer(body[field], MAX_AMOUNT)
            if not currency:
                abort(400)
    renewal = body["renewal"]
    if renewal is not None and _integer(renewal, 253402300799) % DAY:
        abort(400)
    steps = body["steps"]
    if (type(steps) is not list or len(steps) > len(STEPS)
            or any(type(s) is not str or s not in STEPS for s in steps)
            or len(set(steps)) != len(steps)):
        abort(400)
    return body


def _report(conn, owner, ids, now):
    rows = {vm: (version, currency, sub, storage, renewal, json.loads(steps))
            for vm, version, currency, sub, storage, renewal, steps in conn.execute(
                """SELECT vm,version,currency,subscription,storage,renewal,steps
                   FROM vm_plans WHERE owner=?""", (owner,))}
    machines = []
    totals = {}
    for vm in ids:
        version, currency, sub, storage, renewal, steps = rows.get(vm, (0, "", None, None, None, {}))
        machines.append(dict(vm=vm, version=version, currency=currency, subscription=sub,
                             storage=storage, renewal=renewal, steps=steps))
        if sub is not None or storage is not None:
            group = totals.setdefault(currency, dict(subscription=0, storage=0, total=0))
            group["subscription"] += sub or 0
            group["storage"] += storage or 0
            group["total"] += (sub or 0) + (storage or 0)
    return jsonify(now=now, machines=machines, totals=totals)


def _save(conn, owner, body, now):
    vm = body["vm"]
    current = conn.execute("SELECT version,steps FROM vm_plans WHERE owner=? AND vm=?",
                           (owner, vm)).fetchone()
    version, previous = (current[0], json.loads(current[1])) if current else (0, {})
    if version != body["base"]:
        abort(409)
    # Only the relay assigns completion times. Unchecking removes the attestation.
    steps = {key: previous.get(key, now) for key in body["steps"]}
    conn.execute("""INSERT INTO vm_plans
        (owner,vm,version,currency,subscription,storage,renewal,steps) VALUES(?,?,?,?,?,?,?,?)
        ON CONFLICT(owner,vm) DO UPDATE SET version=excluded.version,currency=excluded.currency,
        subscription=excluded.subscription,storage=excluded.storage,
        renewal=excluded.renewal,steps=excluded.steps""",
        (owner, vm, version+1, body["currency"], body["subscription"], body["storage"],
         body["renewal"], json.dumps(steps, separators=(",", ":"))))


def install(app, config, database, account, clock):
    with closing(sqlite3.connect(database)) as conn, conn:
        conn.executescript(SCHEMA)
        conn.execute("""DELETE FROM vm_plans WHERE
            (vm='local' AND owner<>?) OR (vm<>'local' AND NOT EXISTS
                (SELECT 1 FROM machines m WHERE m.owner=vm_plans.owner AND m.id=vm_plans.vm))""",
                     (config["owner"],))

    @app.route("/google/planner", methods=["GET", "POST"])
    def planner():
        write = request.method == "POST"
        with closing(sqlite3.connect(database)) as conn, conn:
            conn.execute("BEGIN IMMEDIATE" if write else "BEGIN")
            owner = account(conn)
            if request.query_string or (not write and request.content_length):
                abort(400)
            now = int(clock())
            ids = [row[0] for row in conn.execute(
                "SELECT id FROM machines WHERE owner=? AND id<>'local' ORDER BY id LIMIT 33", (owner,))]
            if len(ids) > 32:
                abort(503)  # never silently undercount a fleet beyond the directory limit
            if owner == config["owner"]:
                ids.insert(0, "local")
            if write:
                body = _request()
                if body["vm"] not in ids:
                    abort(404)
                _save(conn, owner, body, now)
            response = _report(conn, owner, ids, now)
            response.headers["Cache-Control"] = "no-store"
            return response
