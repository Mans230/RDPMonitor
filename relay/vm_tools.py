"""Additional per-machine diagnostics. Accessible only to the machine owner."""
from contextlib import closing
import json
import socket
import sqlite3

from flask import abort, jsonify, request
import vm_history
import vm_inventory
import vm_planner


def forget(conn, owner, vm):
    vm_history.forget(conn, owner, vm)
    vm_planner.forget(conn, owner, vm)
    conn.execute("DELETE FROM vm_tools WHERE owner=? AND vm=?", (owner, vm))


def watch_changes(previous, current, check, event):
    before = {item["id"]: item for item in (previous or {}).get("items", [])}
    for item in current["items"]:
        key, status = item["id"], item["status"]
        label = item["label"]
        prior = before.pop(key, None)
        if status == "unknown":
            continue
        if prior and item["exits"] > prior["exits"]:
            event("watchdog", f"{label} · observed an interruption")
        prefix = "watch:" + key + ":"
        check(prefix + "down", status == "stopped", f"{label} is stopped", "critical")
        if status == "running":
            if (item["over_budget"] or item.get("budget_checked")
                    or (item["cpu"] is not None and item["memory_mb"] is not None)):
                check(prefix + "budget", item["over_budget"], f"{label} over resource budget")
            if item["memory_mb"] is not None:
                check(prefix + "growth", item["growth"], f"{label} memory growth")
        check(prefix + "exits", item["exits"] >= 3, f"{label} repeated interruptions")
    # Retire issues for targets deliberately removed from a valid configuration.
    # An absent source or unknown reading never proves recovery.
    for key, old in before.items():
        for suffix in ("down", "budget", "growth", "exits"):
            check(f"watch:{key}:{suffix}", False, old["label"] + " removed from watch list")


def observe(conn, owner, vm, row, now, check, event):
    frame = (row or {}).get("extra")
    recent = frame and 0 <= now-frame["at"] <= 45 and 0 <= now-row["ts"] <= 45
    history_row = dict(row, rdp=frame.get("rdp")) if recent else row
    vm_history.observe(conn, owner, vm, history_row, now)
    if not recent:
        return
    prior = conn.execute("SELECT at,detail FROM vm_tools WHERE owner=? AND vm=?", (owner, vm)).fetchone()
    if prior and frame["at"] <= prior[0]:
        return
    state = json.loads(prior[1]) if prior else {}
    watch = frame.get("watchdog")
    previous = state.get("watchdog")
    if watch is not None and 0 <= now - watch["at"] <= 90:
        if not previous or watch["at"] > previous["at"]:
            watch_changes(previous, watch, check, event)
            state["watchdog"] = dict(watch, recovery=frame.get("recovery"))
        elif watch["at"] == previous["at"] and frame.get("recovery") is not None:
            # A local recovery attempt may finish between two watchdog samples.
            previous["recovery"] = frame["recovery"]
    inventory = frame.get("inventory")
    if (inventory is not None and 0 <= now - inventory["at"] <= vm_inventory.MAX_AGE
            and inventory["at"] > state.get("inventory", {}).get("at", 0)):
        # Keep one comparison point through a failed scan. The latest owner
        # reading must still show unknown, never the older product list.
        previous = state.get("inventory")
        if previous and previous["software"] is None:
            previous = dict(previous, software=state.get("last_software"))
        vm_inventory.observe(previous, inventory, now, check, event)
        if inventory["software"] is None and previous and previous["software"] is not None:
            state["last_software"] = previous["software"]
        else:
            state.pop("last_software", None)
        state["inventory"] = inventory
    if state:
        conn.execute("INSERT OR REPLACE INTO vm_tools VALUES(?,?,?,?)",
                     (owner, vm, frame["at"], json.dumps(state, separators=(",", ":"))))


def read(conn, owner, vm, name, now, at=None):
    row = conn.execute("""SELECT f.last_seen,t.detail FROM fleet_state f
        LEFT JOIN vm_tools t ON t.owner=f.owner AND t.vm=f.vm
        WHERE f.owner=? AND f.vm=?""", (owner, vm)).fetchone()
    last, raw = row or (None, None)
    state = json.loads(raw) if raw else {}
    return dict(vm=vm, name=name, now=now, last_seen=last,
                watchdog=state.get("watchdog"), inventory=state.get("inventory"),
                history=vm_history.describe(conn, owner, vm, now, at))


def install(app, config, database, account, clock):
    with closing(sqlite3.connect(database)) as conn, conn:
        conn.execute("""CREATE TABLE IF NOT EXISTS vm_tools (
            owner TEXT, vm TEXT, at INTEGER NOT NULL, detail TEXT NOT NULL, PRIMARY KEY(owner,vm))""")
        vm_history.schema(conn)
        # A previous release may have unlinked a VM during a rollback.
        for table in ("vm_tools", "vm_history_state", "vm_history_points", "vm_history_hours"):
            conn.execute(f"""DELETE FROM {table} WHERE (vm='local' AND owner<>?)
                OR (vm<>'local' AND NOT EXISTS (SELECT 1 FROM machines m
                    WHERE m.id={table}.vm AND m.owner={table}.owner))""", (config["owner"],))
    vm_planner.install(app, config, database, account, clock)

    @app.post("/google/tools")
    def tools():
        with closing(sqlite3.connect(database)) as conn:
            conn.execute("BEGIN")
            owner, now = account(conn), int(clock())
            data = request.get_json()
            if type(data) is not dict or set(data) - {"vm", "at"}:
                abort(400)
            vm, at = data.get("vm"), data.get("at")
            if type(vm) is not str or len(vm) > 64 or (at is not None and
                    (type(at) is not int or not 1 <= at <= now)):
                abort(400)
            if vm == "local":
                if owner != config["owner"]:
                    abort(404)
                name = socket.gethostname()
            else:
                found = conn.execute("SELECT label FROM machines WHERE id=? AND owner=?", (vm, owner)).fetchone()
                if not found:
                    abort(404)
                name = found[0]
            return jsonify(read(conn, owner, vm, name, now, at))
