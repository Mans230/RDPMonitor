"""Owner-only, versioned fleet preferences and sample-driven monitoring rules."""
from contextlib import closing
import json
import sqlite3

from flask import abort, jsonify, request


METRICS = {"cpu": "CPU", "ram": "RAM", "disk": "Fullest disk"}
HISTORY = 20
DAY = 86400
SCHEMA = """
CREATE TABLE IF NOT EXISTS fleet_policy_versions (
 owner TEXT NOT NULL, vm TEXT NOT NULL, version INTEGER NOT NULL,
 at INTEGER NOT NULL, restored_from INTEGER, policy TEXT NOT NULL,
 PRIMARY KEY(owner,vm,version));
CREATE TABLE IF NOT EXISTS fleet_policy_state (
 owner TEXT NOT NULL, vm TEXT NOT NULL, metric TEXT NOT NULL,
 effective INTEGER NOT NULL, last INTEGER, since INTEGER, active INTEGER NOT NULL,
 replacing INTEGER NOT NULL, PRIMARY KEY(owner,vm,metric));
"""


def defaults():
    return dict(alias="", group="", favorite=False, tags=[], notifications=True, windows=[], rules={})


def _integer(value, low=0, high=2**63-1):
    if type(value) is not int or not low <= value <= high:
        abort(400)
    return value


def _fields(data, *names):
    if not isinstance(data, dict) or set(data) != set(names):
        abort(400)


def _label(value, limit):
    if not isinstance(value, str) or not value.isprintable() or len(value) > limit:
        abort(400)
    return value.strip()


def _validate(policy, now, previous):
    _fields(policy, *defaults())
    policy["alias"] = _label(policy["alias"], 64)
    policy["group"] = _label(policy["group"], 32)
    if type(policy["favorite"]) is not bool or type(policy["notifications"]) is not bool:
        abort(400)
    tags = policy["tags"]
    if not isinstance(tags, list) or len(tags) > 8:
        abort(400)
    tags = [_label(t, 24) for t in tags]
    if any(not t or "," in t for t in tags) or len({t.casefold() for t in tags}) != len(tags):
        abort(400)
    policy["tags"] = tags

    windows = policy["windows"]
    if not isinstance(windows, list) or len(windows) > 8:
        abort(400)
    for window in windows:
        _fields(window, "start", "end")
        start = _integer(window["start"], 1, now + 366*DAY)
        end = _integer(window["end"], start + 1, start + 7*DAY)
        if end <= now and window not in previous["windows"]:
            abort(400)
    windows.sort(key=lambda w: w["start"])
    if any(a["end"] > b["start"] for a, b in zip(windows, windows[1:])):
        abort(400)

    rules = policy["rules"]
    if not isinstance(rules, dict) or not rules.keys() <= METRICS.keys():
        abort(400)
    for rule in rules.values():
        _fields(rule, "enabled", "severity", "threshold", "recovery", "duration", "recovery_duration")
        if type(rule["enabled"]) is not bool or rule["severity"] not in ("warning", "critical"):
            abort(400)
        threshold = _integer(rule["threshold"], 1, 100)
        _integer(rule["recovery"], 0, threshold-1)
        _integer(rule["duration"], 0, DAY)
        _integer(rule["recovery_duration"], 0, DAY)
    return policy


def _current(conn, owner, vm):
    row = conn.execute("""SELECT version,policy FROM fleet_policy_versions
        WHERE owner=? AND vm=? ORDER BY version DESC LIMIT 1""", (owner, vm)).fetchone()
    return (row[0], json.loads(row[1])) if row else (0, defaults())


def read(conn, owner, vm, now):
    """Health projection. Never include full policies or their history here."""
    _, policy = _current(conn, owner, vm)
    until = next((w["end"] for w in policy.pop("windows") if w["start"] <= now < w["end"]), None)
    policy.pop("rules")
    return dict(policy, maintenance=until is not None, maintenance_until=until)


def forget(conn, owner, vm):
    for table in ("fleet_policy_state", "fleet_policy_versions"):
        conn.execute(f"DELETE FROM {table} WHERE owner=? AND vm=?", (owner, vm))


def _history(conn, owner, vm):
    rows = conn.execute("""SELECT version,at,restored_from,policy FROM fleet_policy_versions
        WHERE owner=? AND vm=? ORDER BY version DESC""", (owner, vm))
    versions = [dict(version=v, at=at, restored_from=source, policy=json.loads(raw))
                for v, at, source, raw in rows]
    if len(versions) < HISTORY:
        versions.append(dict(version=0, at=None, restored_from=None, policy=defaults()))
    return versions


def _write(conn, owner, vm, body, now):
    version, previous = _current(conn, owner, vm)
    if _integer(body.get("base")) != version:
        abort(409)
    source = None
    if body["op"] == "restore":
        _fields(body, "op", "vm", "base", "version")
        source = _integer(body["version"])
        policy = next((v["policy"] for v in _history(conn, owner, vm) if v["version"] == source), None)
        if policy is None:
            abort(404)
    else:
        _fields(body, "op", "vm", "base", "policy")
        policy = _validate(body["policy"], now, previous)
    if policy == previous:
        return

    version += 1
    conn.execute("INSERT INTO fleet_policy_versions VALUES(?,?,?,?,?,?)",
                 (owner, vm, version, now, source, json.dumps(policy, separators=(",", ":"))))
    conn.execute("DELETE FROM fleet_policy_versions WHERE owner=? AND vm=? AND version<=?",
                 (owner, vm, version-HISTORY))
    for metric in METRICS:
        if previous["rules"].get(metric) == policy["rules"].get(metric):
            continue
        # A change resets only this metric, even on restore. Preserve an outstanding
        # close across multiple saves before the next evaluator tick.
        conn.execute("""INSERT INTO fleet_policy_state VALUES(?,?,?,?,NULL,NULL,0,0)
            ON CONFLICT(owner,vm,metric) DO UPDATE SET effective=excluded.effective,
            last=NULL,since=NULL,replacing=active OR replacing,active=0""", (owner, vm, metric, now))


def install(app, config, database, account, clock):
    with closing(sqlite3.connect(database)) as conn, conn:
        conn.executescript(SCHEMA)
        for table in ("fleet_policy_state", "fleet_policy_versions"):
            conn.execute(f"DELETE FROM {table} WHERE vm='local' AND owner<>?", (config["owner"],))

    @app.route("/google/policy", methods=["GET", "POST"])
    def policy():
        with closing(sqlite3.connect(database)) as conn, conn:
            conn.execute("BEGIN IMMEDIATE" if request.method == "POST" else "BEGIN")
            owner = account(conn)
            now = int(clock())
            if request.method != "POST":
                ids = [r[0] for r in conn.execute("SELECT id FROM machines WHERE owner=? ORDER BY id", (owner,))]
                if owner == config["owner"]:
                    ids.insert(0, "local")
                return jsonify(now=now, machines=[dict(id=v, **read(conn, owner, v, now)) for v in ids])

            if request.content_length is None or request.content_length > 16384:
                abort(413)
            try:
                body = request.get_json()
            except RecursionError:
                abort(400)
            if not isinstance(body, dict):
                abort(400)
            vm = _label(body.get("vm"), 64)
            if vm == "local":
                if owner != config["owner"]:
                    abort(404)
                name = "Local VM"
            else:
                machine = conn.execute("SELECT label FROM machines WHERE id=? AND owner=?", (vm, owner)).fetchone()
                if not machine:
                    abort(404)
                name = machine[0]
            if body.get("op") == "read":
                _fields(body, "op", "vm")
            elif body.get("op") in ("save", "restore"):
                _write(conn, owner, vm, body, now)
            else:
                abort(400)
            return jsonify(now=now, vm=vm, name=name, versions=_history(conn, owner, vm))


def _value(row, metric):
    def percent(item):
        n = item.get("pct") if isinstance(item, dict) else None
        return n if type(n) in (int, float) and 0 <= n <= 100 else None

    if metric != "disk":
        return percent(row.get(metric))
    values = [percent(d) for d in row.get("disks") or []]
    return max(values) if values and None not in values else None


def evaluate(conn, owner, vm, row, now, check):
    """Advance only on new, fresh samples in the caller's incident transaction."""
    states = conn.execute("""SELECT metric,effective,last,since,active,replacing
        FROM fleet_policy_state WHERE owner=? AND vm=?""", (owner, vm)).fetchall()
    if not states:
        return
    rules = _current(conn, owner, vm)[1]["rules"]
    ts = row.get("ts") if row else None
    fresh = type(ts) is int and 0 <= now-ts <= 45
    for metric, effective, last, since, active, replacing in states:
        key = (owner, vm, metric)
        kind = "custom_" + metric
        rule = rules.get(metric)
        if replacing:
            check(kind, False, f"Custom {METRICS[metric]} rule changed")
        if not rule or not rule["enabled"]:
            conn.execute("DELETE FROM fleet_policy_state WHERE owner=? AND vm=? AND metric=?", key)
            continue
        if replacing:
            # Avoid closing and reopening the same kind in one tick.
            conn.execute("UPDATE fleet_policy_state SET replacing=0 WHERE owner=? AND vm=? AND metric=?", key)
            continue
        if not fresh or ts < effective or (last is not None and ts <= last):
            if since is not None and (row is None or now-last > 45):
                conn.execute("UPDATE fleet_policy_state SET since=NULL WHERE owner=? AND vm=? AND metric=?", key)
            continue

        value = _value(row, metric)
        matches = value is not None and (value <= rule["recovery"] if active else value >= rule["threshold"])
        if not matches:
            since = None
        else:
            if since is None or last is None or ts-last > 45:
                since = ts
            duration = rule["recovery_duration"] if active else rule["duration"]
            if ts-since >= duration:
                active = not active
                title = (f"Custom {METRICS[metric]} usage at least {rule['threshold']}%"
                         + (f" for {rule['duration']}s" if rule["duration"] else ""))
                check(kind, active, title, rule["severity"])
                since = None
        conn.execute("""UPDATE fleet_policy_state SET last=?,since=?,active=?
            WHERE owner=? AND vm=? AND metric=?""", (ts, since, active, *key))
