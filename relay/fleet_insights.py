"""Bounded reporting coverage and resource trends in the caller's transaction."""
from collections import Counter
import math

BUCKET = 300
DAY = 86400
HISTORY = 7200
FRESH = 45
SILENT = 90
MAX_TICK = 20
METRICS = {"cpu": "CPU", "ram": "RAM", "disk": "Fullest disk"}


def schema(conn):
    conn.execute("""CREATE TABLE IF NOT EXISTS fleet_insight_state (
        owner TEXT, vm TEXT, started INTEGER, tick INTEGER, sampled INTEGER,
        cpu REAL, ram REAL, disk REAL, drive TEXT, PRIMARY KEY(owner,vm)) WITHOUT ROWID""")
    conn.execute("""CREATE TABLE IF NOT EXISTS fleet_coverage (
        owner TEXT, vm TEXT, bucket INTEGER, up INTEGER, down INTEGER,
        PRIMARY KEY(owner,vm,bucket)) WITHOUT ROWID""")
    conn.execute("""CREATE TABLE IF NOT EXISTS fleet_days (
        owner TEXT, vm TEXT, day INTEGER, up INTEGER, down INTEGER,
        PRIMARY KEY(owner,vm,day)) WITHOUT ROWID""")
    conn.execute("""CREATE TABLE IF NOT EXISTS fleet_trends (
        owner TEXT, vm TEXT, bucket INTEGER, metric TEXT, count INTEGER,
        time_sum INTEGER, total REAL, PRIMARY KEY(owner,vm,bucket,metric)) WITHOUT ROWID""")


def forget(conn, owner, vm):
    for table in ("fleet_insight_state", "fleet_coverage", "fleet_days", "fleet_trends"):
        conn.execute(f"DELETE FROM {table} WHERE owner=? AND vm=?", (owner, vm))


def _pct(item):
    value = item.get("pct") if isinstance(item, dict) else None
    if type(value) in (float, int) and 0 <= value <= 100:
        return value


def _fullest(disks):
    if not isinstance(disks, list) or not disks or any(_pct(d) is None for d in disks):
        return None, None
    disk = max(disks, key=_pct)
    # Detect a new leading volume or resize. Neither identifier leaves the relay.
    return _pct(disk), f"{disk.get('mount')}:{disk.get('total')}"


def _bucket(t):
    return t - t % BUCKET


def _coverage(conn, owner, vm, tick, now, sampled):
    # Accrue only the interval ending at this evaluation. Never fill a monitor gap
    # or backdate a newly received reading to an earlier monitoring decision.
    while tick < now:
        bucket = _bucket(tick)
        end = min(now, bucket + BUCKET)
        up = max(0, min(end, sampled + FRESH) - tick)
        down = max(0, end - max(tick, sampled + SILENT))
        if up or down:
            conn.execute("""INSERT INTO fleet_coverage VALUES (?,?,?,?,?)
                ON CONFLICT(owner,vm,bucket) DO UPDATE SET up=up+excluded.up, down=down+excluded.down""",
                         (owner, vm, bucket, up, down))
            conn.execute("""INSERT INTO fleet_days VALUES(?,?,?,?,?)
                ON CONFLICT(owner,vm,day) DO UPDATE SET up=up+excluded.up, down=down+excluded.down""",
                         (owner, vm, tick // DAY, up, down))
        tick = end


def observe(conn, owner, vm, row, now):
    prior = conn.execute("""SELECT started,tick,sampled,cpu,ram,disk,drive
        FROM fleet_insight_state WHERE owner=? AND vm=?""", (owner, vm)).fetchone()
    started, tick, sampled, cpu, ram, disk, drive = prior or (now, now, None, None, None, None, None)
    if now < tick:
        return  # Do not count an interval twice on clock rollback.
    if now // DAY != tick // DAY:
        conn.execute("DELETE FROM fleet_days WHERE owner=? AND vm=? AND day<?",
                     (owner, vm, now // DAY - 29))
    if _bucket(now) != _bucket(tick):
        conn.execute("DELETE FROM fleet_coverage WHERE owner=? AND vm=? AND bucket<?",
                     (owner, vm, _bucket(now) - DAY))
        conn.execute("DELETE FROM fleet_trends WHERE owner=? AND vm=? AND bucket<?",
                     (owner, vm, _bucket(now) - HISTORY))

    if now - tick > MAX_TICK:
        conn.execute("DELETE FROM fleet_trends WHERE owner=? AND vm=?", (owner, vm))
    elif sampled is not None:
        _coverage(conn, owner, vm, tick, now, sampled)

    ts = row.get("ts") if isinstance(row, dict) else None
    if type(ts) is int and 0 <= now - ts <= FRESH and (sampled is None or ts > sampled):
        cpu, ram = _pct(row.get("cpu")), _pct(row.get("ram"))
        prior_disk = disk
        disk, next_drive = _fullest(row.get("disks"))
        if sampled is not None and max(ts, tick) - sampled > FRESH:
            conn.execute("DELETE FROM fleet_trends WHERE owner=? AND vm=?", (owner, vm))
        for key, value in (("cpu", cpu), ("ram", ram), ("disk", disk)):
            if key == "disk" and value is None and prior_disk is None:
                continue
            if value is None or (key == "disk" and next_drive != drive):
                conn.execute("DELETE FROM fleet_trends WHERE owner=? AND vm=? AND metric=?",
                             (owner, vm, key))
            if value is not None:
                conn.execute("""INSERT INTO fleet_trends VALUES(?,?,?,?,1,?,?)
                    ON CONFLICT(owner,vm,bucket,metric) DO UPDATE SET
                    count=count+1, time_sum=time_sum+excluded.time_sum, total=total+excluded.total""",
                             (owner, vm, _bucket(ts), key, ts, value))
        drive, sampled = next_drive, ts
    conn.execute("INSERT OR REPLACE INTO fleet_insight_state VALUES(?,?,?,?,?,?,?,?,?)",
                 (owner, vm, started, now, sampled, cpu, ram, disk, drive))


def _score(values, issues):
    missing = [METRICS[k] for k, value in values.items() if value is None]
    if missing:
        return None, ["Missing readings for " + ", ".join(missing) + "."]
    score = 100
    reasons = []
    for key, value in values.items():
        for threshold, cost in ((95, 20), (90, 15), (80, 5)):
            if value >= threshold:
                reasons.append(f"{METRICS[key]} at least {threshold}% costs {cost} points.")
                score -= cost
                break
    counts = Counter(i["severity"] for i in issues if i.get("resolved_at") is None)
    for severity, cost in (("critical", 20), ("warning", 10)):
        count = counts[severity]
        if count:
            noun = "incident costs" if count == 1 else "incidents cost"
            reasons.append(f"{count} open {severity} {noun} {count * cost} points.")
            score -= count * cost
    if score < 0:
        reasons.append("Score cannot fall below zero.")
    return max(0, score), reasons or ["All readings below 80% and no open incidents."]


def _trend(points, current, sampled, now):
    if current is None:
        return {"outlook": "unavailable"}
    result = {"outlook": "at_limit" if current >= 90 else "need_data"}
    if len(points) < 3 or points[-1][0] - points[0][0] < 600:
        return result

    # Regress bucket means on actual sample times, giving each bucket equal weight.
    n = len(points)
    x0 = sum(x for x, _ in points) / n
    y0 = sum(y for _, y in points) / n
    xx = sum((x - x0)**2 for x, _ in points)
    xy = sum((x - x0)*(y - y0) for x, y in points)
    slope = xy / xx
    span = points[-1][0] - points[0][0]
    result.update(rate_pph=round(slope * 3600, 2), span_s=int(span))
    if current >= 90 or n < 6 or span < 1500:
        return result

    yy = sum((y - y0)**2 for _, y in points)
    rise = slope * span
    predicted = y0 + slope * (sampled - x0)
    if rise < 2:
        result["outlook"] = "no_rise"
    elif xy**2 < 0.85 * xx * yy or abs(current - predicted) > max(1, rise * 0.2):
        result["outlook"] = "unstable"
    else:
        eta = math.ceil((90 - current) / slope)
        if eta > min(2 * int(span), HISTORY):
            result["outlook"] = "too_far"
        elif eta > now - sampled:
            result.update(outlook="estimated", eta_s=eta - (now - sampled))
    return result


def describe(conn, owner, vm, now, status, issues):
    # Omit the oldest partial bucket so no interval before the window is counted.
    start = _bucket(now + BUCKET - 1) - DAY
    row = conn.execute("""SELECT started,tick,sampled,cpu,ram,disk
        FROM fleet_insight_state WHERE owner=? AND vm=?""", (owner, vm)).fetchone()
    result = dict(score=None, reasons=["Waiting for a fresh reading."], uptime_pct=None,
                  observed_s=0, downtime_s=0, unknown_s=0, trends={})
    if not row or now < row[1]:
        return result

    started, tick, sampled, *readings = row
    up, down = conn.execute("""SELECT coalesce(sum(up),0),coalesce(sum(down),0)
        FROM fleet_coverage WHERE owner=? AND vm=? AND bucket BETWEEN ? AND ?""",
                            (owner, vm, start, now)).fetchone()
    month_up, month_down = conn.execute("""SELECT coalesce(sum(up),0),coalesce(sum(down),0)
        FROM fleet_days WHERE owner=? AND vm=? AND day BETWEEN ? AND ?""",
        (owner, vm, now // DAY - 29, now // DAY)).fetchone()
    month_total = month_up + month_down
    result.update(month_uptime_pct=round(100 * month_up / month_total, 3) if month_total else None,
                  month_observed_s=month_total, month_downtime_s=month_down)
    observed = up + down
    result.update(observed_s=observed, downtime_s=down, unknown_s=now - max(start, started) - observed,
                  uptime_pct=round(100 * up / observed, 3) if observed else None)
    if status != "online" or now - tick > MAX_TICK or sampled is None or not 0 <= now - sampled <= FRESH:
        return result

    values = dict(zip(METRICS, readings))
    result["score"], result["reasons"] = _score(values, issues)
    points = {k: [] for k in METRICS}
    for key, ts, value in conn.execute("""SELECT metric,time_sum*1.0/count,total/count
            FROM fleet_trends WHERE owner=? AND vm=? AND bucket BETWEEN ? AND ?
            ORDER BY bucket LIMIT ?""",
            (owner, vm, now - HISTORY, now, len(METRICS) * (HISTORY // BUCKET + 1))):
        points[key].append((ts, value))
    result["trends"] = {k: _trend(points[k], values[k], sampled, now) for k in METRICS}
    return result
