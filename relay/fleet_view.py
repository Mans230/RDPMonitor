"""Shared read-only projection of an account's persisted monitoring records."""
from collections import Counter
import json
import socket
import sqlite3
import fleet_insights


def status(vm, first, last, now):
    if last is not None and 0 <= now-last <= 45:
        return "online"
    if now - (last if last is not None else first) < 90:
        return "waiting" if last is None else "stale"
    return "stale" if vm == "local" else "offline"


def report(conn, owner, now, local_owner, push_available=False):
    conn.row_factory = sqlite3.Row
    machines = list(conn.execute("SELECT id,label FROM machines WHERE owner=? ORDER BY label,id", (owner,)))
    if owner == local_owner:
        machines.insert(0, ("local", socket.gethostname()))
    incidents = [dict(r) for r in conn.execute("""SELECT id,vm,kind,severity,title,opened_at,
        acknowledged_at,resolved_at, n.muted_until, n.outcome AS delivery
        FROM fleet_incidents LEFT JOIN fleet_notice n ON n.incident=id WHERE owner=?
        ORDER BY resolved_at IS NOT NULL, id DESC""", (owner,))]
    counts = Counter(i["vm"] for i in incidents if i["resolved_at"] is None)
    events = [dict(r) for r in conn.execute("""SELECT id,vm,kind,title,at FROM fleet_events
        WHERE owner=? ORDER BY at DESC,id DESC""", (owner,))]
    result = []
    for vm, name in machines:
        first, last, raw = conn.execute("""SELECT first_seen,last_seen,detail FROM fleet_state
            WHERE owner=? AND vm=?""", (owner, vm)).fetchone() or (now, None, "{}")
        detail = json.loads(raw)
        current = status(vm, first, last, now)
        item = dict(id=vm, name=name, status=current, last_seen=last, open_count=counts[vm],
                    backup=detail.get("backup"))
        for key in ("cpu", "ram", "disk"):
            item[key] = detail.get(key) if current == "online" else None
        item["policy"] = detail.get("policy", {})
        active = [i for i in incidents if i["vm"] == vm and i["resolved_at"] is None]
        item["insights"] = fleet_insights.describe(conn, owner, vm, now, current, active)
        result.append(item)
    result.sort(key=lambda m: (not m["policy"].get("favorite"), m["name"].casefold()))
    return dict(now=now, push_available=push_available, machines=result,
                incidents=incidents, events=events)
