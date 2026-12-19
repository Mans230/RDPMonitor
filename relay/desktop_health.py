"""Windows relay operator's read-only local dashboard. No network or stored login."""
from contextlib import closing
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import re
import sqlite3
import sys
import time

import app_watch
from fleet_view import report
import vm_history
import vm_inventory
import watch_recovery


ADVANCED = {
    "History": ("VM", "Recorded", "Measurement", "Value", "Same UTC hour", "Same weekday (UTC)"),
    "Inventory": ("VM", "Recorded", "Source", "Measurement", "Value"),
    "Watchdog": ("VM", "Recorded", "Target", "Observation", "Process age (s)", "Stopped (s)", "CPU",
                 "MiB", "Stops/restarts (1h)", "Signals"),
    "Plans": ("VM", "Subscription/mo", "Storage/mo", "Renewal (UTC)", "Checked",
              "Contacts", "Access", "Backup copy", "Restore target", "Verification", "Handover"),
    "Compare": ("VM", "Contact", "Last reading", "CPU", "RAM", "Fullest disk", "Open",
                "Score", "24h uptime", "Observed (s)", "Last success", "Restore drill",
                "Subscription/mo", "Storage/mo", "Renewal (UTC)", "Checked"),
}
STEPS = ("contacts", "access", "copy", "target", "verify", "handover")
RECOVERY = {"reserved": "Attempt recorded, outcome unknown", "requested": "Start requested",
            "failed": "Service check or start failed", "skipped": "Start skipped",
            "manual": "Manual recovery notice logged", "notice_failed": "Notice failed"}


def _plan(conn, key, now):
    # The desktop Python installation has Tk and the standard library, no Flask.
    row = conn.execute("""SELECT currency,subscription,storage,renewal,steps
        FROM vm_plans WHERE owner=? AND vm=? AND length(steps)<=512""", key).fetchone()
    if not row:
        return None
    currency, sub, storage, renewal, raw = row
    steps = json.loads(raw)
    if (type(steps) is not dict or set(steps).difference(STEPS)
            or any(type(t) is not int or not 0 < t <= now for t in steps.values())
            or (currency and not re.fullmatch("[A-Z]{3}", currency))
            or any(v is not None and (not currency or type(v) is not int or not 0 <= v <= 99_999_999_999)
                   for v in (sub, storage))
            or renewal is not None and (type(renewal) is not int or not 0 <= renewal <= 253402300799
                                         or renewal % 86400)):
        return None
    return dict(currency=currency, subscription=sub, storage=storage, renewal=renewal, steps=steps)


def _tools(conn, key, now, item, pages):
    row = conn.execute("""SELECT at,detail FROM vm_tools
        WHERE owner=? AND vm=? AND length(detail)<=16384""", key).fetchone()
    if not row or not 0 < row[0] <= now:
        return
    state = json.loads(row[1])
    if not isinstance(state, dict):
        return
    # The frame may advance while a single source is still cached. Check each
    # section's own time, and never call any sampler or recovery entry point.
    for page, module, age in (("Inventory", vm_inventory, vm_inventory.MAX_AGE), ("Watchdog", app_watch, 90)):
        field = page.lower()
        if page not in pages or not isinstance(state.get(field), dict):
            continue
        value = state[field].copy()
        recovery = value.pop("recovery", None) if page == "Watchdog" else None
        try:
            # Validate the archived shape at collection time, then enforce
            # freshness independently so stale states can still be labelled.
            if type(value.get("at")) is not int or not 0 < value["at"] <= row[0]:
                continue
            sample = module.validate(value, value["at"])
            if item["status"] != "online" or now - sample["at"] > age:
                item[field] = dict(at=sample["at"], stale=True)
            else:
                item[field] = sample
            if recovery is not None:
                item[field]["recovery"] = watch_recovery.validate(recovery, row[0])
                item[field]["targets"] = {r["id"]: r["label"] for r in sample["items"]}
        except (ValueError, TypeError):
            continue


def snapshot(database, now, *, page=None, vm=None, at=None):
    # The protected service directory already restricts read access to operators.
    # This viewer never opens google.json, queries credentials or selects other accounts.
    with closing(sqlite3.connect(database.resolve().as_uri() + "?mode=ro", uri=True, timeout=.2)) as conn:
        conn.execute("PRAGMA query_only=ON")
        conn.execute("BEGIN")
        (owner,), = conn.execute("SELECT owner FROM fleet_state WHERE vm='local'").fetchall()
        evaluated, = conn.execute("SELECT evaluated FROM fleet_clock WHERE id=1").fetchone()
        if not owner:
            raise ValueError("Missing local owner")
        data = report(conn, owner, now, owner)
        pages = set(ADVANCED) if page is None else {page}.intersection(ADVANCED)
        data["pages"] = pages
        # Only use the authoritative directory from this transaction. Neither
        # a stale selection nor orphaned rows can confer access to a machine.
        for item in data["machines"]:
            if not 0 <= now - evaluated <= 45 and item["status"] == "online":
                item.update(status="stale", cpu=None, ram=None, disk=None)
                item["insights"].update(score=None, trends={}, reasons=["Monitor delayed."])
            if not pages or (vm is not None and vm != item["id"]):
                continue
            key = (owner, item["id"])
            # Missing optional tables on rollback or bad optional JSON should
            # not take down the fleet view or another source.
            if pages & {"Inventory", "Watchdog"}:
                try:
                    _tools(conn, key, now, item, pages)
                except (sqlite3.OperationalError, ValueError, TypeError, RecursionError):
                    pass
            if pages & {"Plans", "Compare"}:
                try:
                    item["plan"] = _plan(conn, key, now)
                except (sqlite3.OperationalError, ValueError, TypeError, RecursionError):
                    pass
            if "History" in pages:
                try:
                    item["history"] = vm_history.describe(conn, *key, now, at)
                except (sqlite3.OperationalError, ValueError, TypeError, RecursionError):
                    pass
        return data, evaluated


def stamp(value):
    return datetime.fromtimestamp(value).strftime("%Y-%m-%d %H:%M:%S") if value else "Unknown"


def percent(value):
    return "—" if value is None else f"{value:.0f}%"


def _value(value, unit=""):
    return "Unknown" if value is None else f"{value}{unit}"


def _history(history):
    point = history and history["snapshot"]
    if not point:
        target = history and history["at"]
        yield stamp(target), "No point in the last 10 s" if target else "History unavailable"
        return
    recorded = stamp(point["ts"])
    for metric, title in (("cpu", "CPU"), ("ram", "RAM"), ("disk", "Fullest disk")):
        means = []
        for period in ("hour", "weekday"):
            result = history["baselines"][period][metric]
            means.append(f"{result['mean']:.2f}% ({result['samples']} samples)" if result["samples"] else "—")
        yield recorded, title, _value(point[metric], "%"), *means
    for field, title in (("uptime_s", "Uptime (s)"), ("down_bps", "Download (B/s)"), ("up_bps", "Upload (B/s)")):
        yield recorded, title, _value(point[field])
    rdp = point["rdp"]
    if rdp:
        yield stamp(rdp["ts"]), "RDP active / disconnected", f"{len(rdp['active'])} / {len(rdp['disconnected'])}"
    else:
        yield recorded, "RDP sessions", "Unknown"
    summary = history["sessions"]
    if summary:
        yield recorded, "RDP window start", stamp(summary["since"])
        for field, title in (("peak", "Peak active"), ("observed_s", "Observed (s)"),
                             ("active_s", "Combined active (s)"), ("disconnects", "Observed disconnects")):
            yield recorded, title, summary[field]


def _inventory(sample, now):
    if not sample:
        yield "Unknown", "Inventory unavailable"
        return
    recorded = stamp(sample["at"])
    if sample.get("stale"):
        yield recorded, "Stale inventory"
        return
    yield recorded, "Windows Update cache", "Pending software", _value(sample["pending"])
    yield recorded, "Windows Update cache", "Restart", {None: "Unknown", True: "Required",
                                                        False: "Not indicated"}[sample["reboot"]]
    yield recorded, "Hardware", "Disk health", _value(sample["disk"])
    yield recorded, "Hardware", "Disk temperature", _value(sample["disk_c"], " °C")
    yield recorded, "Hardware", "Thermal zone", _value(sample["zone_c"], " °C")
    certs = sample["certs"]
    if not certs:
        yield recorded, "Certificates", "Selection", "Unknown" if certs is None else "None selected"
    for i, expiry in enumerate(certs or (), 1):
        state = ("Unknown" if expiry is None else "Expired" if expiry <= now else
                 "Due within 30 days" if expiry <= now + 30 * 86400 else "Expires")
        yield recorded, f"Certificate {i}", state, stamp(expiry)
    if sample["software"] is None:
        yield recorded, "Software", "Inventory", "Unknown"
    else:
        for product, version in sorted(sample["software"].items()):
            yield recorded, "Software", product, version or "Version unknown"
        yield recorded, "Software", "Other entries omitted", sample["other"]


def _watchdog(sample):
    if not sample:
        yield "Unknown", "Watchdog unavailable"
        return
    recorded = stamp(sample["at"])
    if sample.get("stale"):
        yield recorded, "Stale watchdog"
    for target in sample.get("items", ()):
        signals = [label for field, label in (("growth", "Memory growth"), ("over_budget", "Over budget"))
                   if target[field]]
        yield (recorded, f"{target['label']} ({target['type']})", target["status"].title(),
               _value(target["uptime_s"]), _value(target.get("downtime_s")) if target["status"] == "stopped" else "—",
               _value(target["cpu"], "%"), _value(target["memory_mb"]),
               target["exits"], ", ".join(signals) or "—")
    recovery = sample.get("recovery")
    if not recovery or not recovery["history"]:
        yield recorded, "Recovery history", "Unavailable" if not recovery else "No recorded attempts"
    else:
        for event in recovery["history"]:
            label = sample["targets"].get(event["id"])
            if label:
                yield stamp(event["at"]), label, RECOVERY[event["result"]]


def _money(currency, value):
    return "—" if value is None else f"{currency} {value // 100}.{value % 100:02d}"


def _costs(plan, now):
    if not plan:
        return ("—", "—", "—", "—")

    due = plan["renewal"]
    renewal = "Unscheduled"
    if due is not None:
        day = datetime.fromtimestamp(due, timezone.utc).date()
        days = due // 86400 - now // 86400
        renewal = f"{day} · " + (f"{-days} d overdue" if days < 0 else f"in {days} d" if days else "today")
    return (_money(plan["currency"], plan["subscription"]), _money(plan["currency"], plan["storage"]), renewal,
            f"{len(plan['steps'])}/{len(STEPS)}")


def tables(data, vm=None, active_only=False):
    names = {m["id"]: m["policy"].get("alias") or m["name"] for m in data["machines"]}
    rows = {name: {} for name in ("Fleet", "Incidents", "Timeline", "Backups", "Health", "Trends", "Settings", *ADVANCED)}
    pages = data.get("pages", ())
    totals = {}
    for item in data["machines"]:
        key, name = item["id"], names[item["id"]]
        if vm and key != vm:
            continue
        label = {"online": "Online", "waiting": "Waiting", "offline": "No contact",
                 "stale": "Sampler delayed" if key == "local" else "Delayed"}[item["status"]]
        rows["Fleet"][key] = (name, label, *(percent(item[k]) for k in ("cpu", "ram", "disk")),
                             item["open_count"], stamp(item["last_seen"]))
        settings = item["policy"]
        insights = item["insights"]
        rows["Settings"][key] = (name, item["name"], settings.get("group") or "—",
                                 ", ".join(settings.get("tags") or []) or "—",
                                 "Yes" if settings.get("favorite") else "No",
                                 "On" if settings.get("notifications", True) else "Off",
                                 stamp(settings["maintenance_until"]) if settings.get("maintenance") else "—")
        score = insights.get("score")
        uptime = insights.get("uptime_pct")
        month = insights.get("month_uptime_pct")
        rows["Health"][key] = (name, "Unknown" if score is None else str(score) + "/100",
                               " ".join(insights["reasons"]),
                               "—" if uptime is None else f"{uptime:.2f}%",
                               "—" if month is None else f"{month:.2f}%",
                               insights["observed_s"], insights["downtime_s"], insights["unknown_s"])
        for metric, trend in insights["trends"].items():
            rate = trend.get("rate_pph")
            eta = trend.get("eta_s")
            rows["Trends"][key + metric] = (name, metric.upper(),
                "—" if rate is None else f"{rate:+.2f}", trend.get("outlook", "").replace("_", " "),
                "—" if eta is None else f"{(eta + 59)//60} min")
        evidence = item["backup"] or {}
        drill = {True: "Passed", False: "Failed", None: "Unknown"}[evidence.get("drill_ok")]
        rows["Backups"][key] = (name, stamp(evidence.get("last_success")), stamp(evidence.get("last_failure")),
                               stamp(evidence.get("last_drill")), drill)
        for page, records in (("History", _history(item.get("history"))),
                              ("Inventory", _inventory(item.get("inventory"), data["now"])),
                              ("Watchdog", _watchdog(item.get("watchdog")))):
            if page in pages:
                for index, record in enumerate(records):
                    rows[page][f"{key}:{index}"] = (name, *record)
        plan = item.get("plan")
        if "Plans" in pages:
            steps = (plan or {}).get("steps", {})
            rows["Plans"][key] = (name, *_costs(plan, data["now"]),
                                  *(stamp(steps[s]) if s in steps else "Unchecked" if plan else "—" for s in STEPS))
            if not vm and plan:
                for field in ("subscription", "storage"):
                    if plan[field] is not None:
                        group = totals.setdefault(plan["currency"], {})
                        group[field] = group.get(field, 0) + plan[field]
        if "Compare" in pages:
            rows["Compare"][key] = (name, label, stamp(item["last_seen"]), *rows["Fleet"][key][2:6],
                                    rows["Health"][key][1], rows["Health"][key][3], insights["observed_s"],
                                    stamp(evidence.get("last_success")), drill, *_costs(plan, data["now"]))
    for currency, group in sorted(totals.items()):
        rows["Plans"]["total:" + currency] = (
            "Total " + _money(currency, sum(group.values())),
            _money(currency, group.get("subscription")), _money(currency, group.get("storage")))
    for issue in data["incidents"]:
        if (vm and issue["vm"] != vm) or (active_only and issue["resolved_at"]):
            continue
        state = "Resolved" if issue["resolved_at"] else "Acknowledged" if issue["acknowledged_at"] else "Open"
        rows["Incidents"][str(issue["id"])] = (names[issue["vm"]], issue["severity"].title(), state,
                                              issue["title"], stamp(issue["opened_at"]),
                                              stamp(issue["resolved_at"]) if issue["resolved_at"] else "—",
                                              issue["delivery"] or "—",
                                              stamp(issue["muted_until"]) if issue["muted_until"] else "—")
    for event in data["events"]:
        if not vm or event["vm"] == vm:
            rows["Timeline"][str(event["id"])] = (stamp(event["at"]), names[event["vm"]], event["title"])
    return rows


def _navigation(history):
    if not history:
        return {}
    pivot = (history["snapshot"] or {}).get("ts") or history["at"]
    links = {"Previous": history["previous"], "Next": history["next"], "Latest": None}
    if pivot:
        for unit, seconds in (("hour", 3600), ("day", 86400), ("week", 604800)):
            links["−1 " + unit] = history["jumps"].get(unit) or pivot - seconds
    return {name: ts for name, ts in links.items() if name == "Latest" or ts and ts > 0}


def default_database():
    # A one-file EXE extracts its modules into a temporary directory.
    base = (Path(os.environ["ProgramData"]) / "RDPMonitorDirect"
            if getattr(sys, "frozen", False) else Path(__file__).resolve().parent)
    return base / "sessions" / "google.db"


def main():
    import tkinter as tk
    from tkinter import ttk

    checking = len(sys.argv) == 3 and sys.argv[1] == "--check-database"
    database = Path(sys.argv[2]) if checking else default_database()
    root = tk.Tk()
    if checking:
        root.withdraw()
    root.title("RDPMonitor  ·  Fleet health")
    root.geometry("1100x580")
    root.minsize(720, 390)
    bar = ttk.Frame(root, padding=14)
    bar.pack(fill="x")
    status = tk.StringVar(value="Reading local monitor…")
    ttk.Label(bar, textvariable=status).pack(side="left")
    active = tk.BooleanVar()
    label = tk.StringVar(value="All VMs")
    picker = ttk.Combobox(bar, state="readonly", textvariable=label, width=24)
    picker.pack(side="right")
    notebook = ttk.Notebook(root)
    notebook.pack(fill="both", expand=True, padx=14, pady=(0, 14))
    advanced = ttk.Notebook(notebook)
    hints = {
        "History": "Recorded points only. Means use earlier samples. RDP totals cover up to 24 UTC hours.",
        "Inventory": "Updates use the Windows cache. Software changes appear in Timeline. Unknown means no evidence.",
        "Watchdog": "Sampled stops may miss short outages. A start request does not confirm recovery.",
        "Plans": "All VMs totals include entered amounts only, grouped by currency. Check times are manual confirmations.",
        "Compare": "Select All VMs to compare. Uptime covers observed intervals only. Costs are monthly estimates.",
    }
    at = None
    links = {}
    buttons = {}

    def navigate(action):
        nonlocal at
        at = links[action]
        refresh()

    views = {}
    headings = {
        "Fleet": ("VM", "Contact", "CPU", "RAM", "Fullest disk", "Open", "Last reading"),
        "Incidents": ("VM", "Severity", "Status", "Incident", "Opened", "Resolved", "Push", "Muted until"),
        "Health": ("VM", "Score", "Explanation", "24h uptime", "30d uptime", "Observed (s)", "Down (s)", "Unknown (s)"),
        "Trends": ("VM", "Resource", "Points/hour", "Outlook", "Time to 90%"),
        "Settings": ("VM", "Computer", "Group", "Tags", "Favorite", "Alerts", "Maintenance until"),
        "Timeline": ("Local time", "VM", "Event"),
        "Backups": ("VM", "Last success", "Last known failure", "Last restore drill", "Result"),
        **ADVANCED,
    }
    widths = {"Recorded": 165, "Measurement": 235, "Source": 185, "Value": 210, "Target": 215,
              "Observation": 255, "Signals": 225, "Same UTC hour": 175, "Same weekday (UTC)": 175,
              "Renewal (UTC)": 205, "Subscription/mo": 145, "Storage/mo": 145, "Stops/restarts (1h)": 145}
    for name, columns in headings.items():
        parent = advanced if name in ADVANCED else notebook
        page = ttk.Frame(parent)
        parent.add(page, text=name)
        if name in hints:
            ttk.Label(page, text=hints[name], padding=8, wraplength=670).pack(anchor="w")
        if name == "History":
            controls = ttk.Frame(page, padding=(8, 0, 8, 8))
            controls.pack(fill="x")
            for action in ("−1 week", "−1 day", "−1 hour", "Previous", "Next", "Latest"):
                button = ttk.Button(controls, text=action, command=lambda a=action: navigate(a))
                button.pack(side="left", padx=2)
                buttons[action] = button
            selection = tk.StringVar()
            ttk.Label(controls, textvariable=selection).pack(side="left", padx=6)
        grid = ttk.Treeview(page, columns=columns, show="headings", selectmode="browse")
        vertical = ttk.Scrollbar(page, orient="vertical", command=grid.yview)
        horizontal = ttk.Scrollbar(page, orient="horizontal", command=grid.xview)
        grid.configure(yscrollcommand=vertical.set, xscrollcommand=horizontal.set)
        vertical.pack(side="right", fill="y")
        horizontal.pack(side="bottom", fill="x")
        grid.pack(fill="both", expand=True)
        for col in columns:
            grid.heading(col, text=col)
            width = 560 if col == "Explanation" else 300 if col in ("Incident", "Event") else 165 if col.startswith("Last") or col in (
                "VM", "Local time", "Opened", "Resolved", "Muted until", "Maintenance until") else 105
            width = widths.get(col, 165 if name == "Plans" and col in columns[5:] else width)
            if name == "Plans" and col == "VM":
                width = 220
            grid.column(col, width=width, minwidth=width)
        views[name] = grid
    notebook.add(advanced, text="Advanced")

    ids = [None]

    def refresh(event=None):
        nonlocal at
        links.clear()
        try:
            now = int(time.time())
            current = ids[max(0, picker.current())]
            page = notebook.tab(notebook.select(), "text")
            if page == "Advanced":
                page = advanced.tab(advanced.select(), "text")
            if page != "History" or event and event.widget == picker or at and at > now:
                at = None
            data, evaluated = snapshot(database, now, page=page, vm=current, at=at)
            ids[:] = [None] + [m["id"] for m in data["machines"]]
            picker["values"] = ["All VMs"] + [f"{i}. {m['name']}" for i, m in enumerate(data["machines"], 1)]
            picker.current(ids.index(current) if current in ids else 0)
            rows = tables(data, ids[picker.current()], active.get())
            if current not in ids:
                at = None
            elif page == "History" and current:
                machine = next(m for m in data["machines"] if m["id"] == current)
                links.update(_navigation(machine.get("history")))
            count = sum(m["open_count"] for m in data["machines"])
            note = "Monitor delayed · cached history" if not 0 <= now-evaluated <= 45 else f"{count} open incidents"
            status.set(f"{note}    ·    Last check {stamp(evaluated)}")
        except (OSError, sqlite3.Error, ValueError, KeyError, TypeError, OverflowError, RecursionError):
            if checking:
                raise
            status.set("Monitor data unavailable. Check service status and local access.")
            rows = {name: {} for name in views}
            picker["values"] = ["All VMs"]
            picker.current(0)
            ids[:] = [None]
            at = None
            links.clear()
        selection.set("Select a VM to browse" if not picker.current() else stamp(at) if at else "Latest stored")
        for action, button in buttons.items():
            button.configure(state="normal" if action in links else "disabled")
        for name, grid in views.items():
            items = rows[name]
            for key in grid.get_children():
                if key not in items:
                    grid.delete(key)
            for index, (key, values) in enumerate(items.items()):
                if grid.exists(key):
                    grid.item(key, values=values)
                    grid.move(key, "", index)
                else:
                    grid.insert("", index, iid=key, values=values)

    def poll():
        refresh()
        root.after(10000, poll)

    picker.bind("<<ComboboxSelected>>", refresh)
    notebook.bind("<<NotebookTabChanged>>", refresh)
    advanced.bind("<<NotebookTabChanged>>", refresh)
    ttk.Checkbutton(bar, text="Open only", variable=active, command=refresh).pack(side="right", padx=12)
    if checking:
        try:
            refresh()
            root.update_idletasks()
            if not views["Fleet"].exists("local"):
                raise ValueError("No local VM in the test database")
            notebook.select(advanced)
            for tab in advanced.tabs():
                advanced.select(tab)
                refresh()
                if not views[advanced.tab(tab, "text")].get_children():
                    raise ValueError("Missing advanced view")
        except Exception:
            sys.exit(1)
        finally:
            root.destroy()
        return
    poll()
    root.mainloop()


if __name__ == "__main__":
    main()
