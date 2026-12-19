"""Owner-scoped measurements. Also shipped standalone in the Windows publisher."""
import ctypes as ct
import json
import os
import re
import secrets
import threading
import time

_HOUR = 3600
_DAY = 24 * _HOUR
_KEEP = 28 * _DAY
_LIMIT = 56
_MAX_TIME = 253402300799
_ACTIVE, _DISCONNECTED, _PROTOCOL = 0, 4, 16
_sampling = threading.Lock()
_aliases = {}


class _Session(ct.Structure):
    # The station name is an opaque pointer. Never dereference it.
    _fields_ = [("id", ct.c_uint32), ("station", ct.c_void_p), ("state", ct.c_int)]


def _enumerate(api):
    entries = ct.POINTER(_Session)()
    count = ct.c_uint32()
    if not api.WTSEnumerateSessionsW(None, 0, 1, ct.byref(entries), ct.byref(count)):
        return None
    try:
        if count.value > 128 or (count.value and not entries):
            return None
        found = {}
        for i in range(count.value):
            entry = entries[i]
            if not entry.id or entry.state not in (_ACTIVE, _DISCONNECTED):
                continue
            buf, size = ct.c_void_p(), ct.c_uint32()
            if not api.WTSQuerySessionInformationW(None, entry.id, _PROTOCOL,
                                                    ct.byref(buf), ct.byref(size)):
                return None
            try:
                if not buf or size.value != ct.sizeof(ct.c_ushort):
                    return None
                if ct.cast(buf, ct.POINTER(ct.c_ushort))[0] == 2:
                    if entry.id in found or len(found) >= _LIMIT:
                        return None
                    found[entry.id] = entry.state
            finally:
                if buf:
                    api.WTSFreeMemory(buf)
        return found
    finally:
        if entries:
            api.WTSFreeMemory(entries)


def _windows():
    api = ct.WinDLL("Wtsapi32.dll", winmode=0x800)  # System32
    ptr, dword = ct.c_void_p, ct.c_uint32
    api.WTSEnumerateSessionsW.argtypes = [ptr, dword, dword, ct.POINTER(ct.POINTER(_Session)), ct.POINTER(dword)]
    api.WTSQuerySessionInformationW.argtypes = [ptr, dword, ct.c_int, ct.POINTER(ptr), ct.POINTER(dword)]
    api.WTSFreeMemory.argtypes = [ptr]
    api.WTSFreeMemory.restype = None
    return _enumerate(api)


def sessions():
    """Bound sampler latency and allow at most one outstanding native call."""
    if os.name != "nt" or not _sampling.acquire(blocking=False):
        return None
    result = []

    def sample():
        try:
            stamp = int(time.time())
            found = _windows()
            if found is None:
                _aliases.clear()
                return
            aliases = {sid: _aliases.get(sid) or secrets.token_hex(8) for sid in found}
            _aliases.clear()
            _aliases.update(aliases)
            result.append(dict(ts=stamp,
                               active=sorted(aliases[k] for k, v in found.items() if v == _ACTIVE),
                               disconnected=sorted(aliases[k] for k, v in found.items() if v == _DISCONNECTED)))
        except (OSError, AttributeError, ValueError, ct.ArgumentError):
            _aliases.clear()
        finally:
            _sampling.release()

    worker = threading.Thread(target=sample, daemon=True)
    try:
        worker.start()
    except RuntimeError:
        _sampling.release()
        return None
    worker.join(0.25)
    return result[0] if result and not worker.is_alive() else None


def validate(value, now):
    if value is None:
        return None
    if type(value) is not dict or value.keys() != {"ts", "active", "disconnected"}:
        raise ValueError("Invalid RDP fields")
    ts, active, disconnected = value["ts"], value["active"], value["disconnected"]
    if (type(ts) is not int or not 0 < ts <= _MAX_TIME or not -10 <= now - ts <= 45
            or type(active) is not list or type(disconnected) is not list
            or len(active) + len(disconnected) > _LIMIT):
        raise ValueError("Invalid RDP observation")
    keys = active + disconnected
    if (any(type(k) is not str or len(k) != 16 or not re.fullmatch("[0-9a-f]{16}", k) for k in keys)
            or len(set(keys)) != len(keys)):
        raise ValueError("Invalid RDP session")
    return dict(ts=min(ts, int(now)), active=sorted(active), disconnected=sorted(disconnected))


def schema(conn):
    conn.execute("""CREATE TABLE IF NOT EXISTS vm_history_state (
        owner TEXT, vm TEXT, tick INTEGER, sampled INTEGER, rdp_ts INTEGER, continuity TEXT,
        PRIMARY KEY(owner,vm)) WITHOUT ROWID""")
    conn.execute("""CREATE TABLE IF NOT EXISTS vm_history_points (
        owner TEXT, vm TEXT, ts INTEGER, fine INTEGER, cpu REAL, ram REAL, disk REAL,
        uptime INTEGER, down REAL, up REAL, details TEXT,
        peak INTEGER, measured INTEGER, active_s INTEGER, drops INTEGER,
        PRIMARY KEY(owner,vm,ts)) WITHOUT ROWID""")
    conn.execute("""CREATE INDEX IF NOT EXISTS vm_history_fine ON vm_history_points(owner,vm,ts)
        WHERE fine=1""")
    conn.execute("""CREATE TABLE IF NOT EXISTS vm_history_hours (
        owner TEXT, vm TEXT, hour INTEGER, cpu REAL, nc INTEGER, ram REAL, nr INTEGER,
        disk REAL, nd INTEGER, peak INTEGER, measured INTEGER, active_s INTEGER, drops INTEGER,
        PRIMARY KEY(owner,vm,hour)) WITHOUT ROWID""")


def forget(conn, owner, vm):
    for table in ("vm_history_state", "vm_history_points", "vm_history_hours"):
        conn.execute(f"DELETE FROM {table} WHERE owner=? AND vm=?", (owner, vm))


def _number(value, maximum):
    if type(value) in (float, int) and 0 <= value <= maximum:
        return round(value, 2)


def _pct(item):
    return _number(item.get("pct"), 100) if isinstance(item, dict) else None


def _rdp(value, now, ts, old_ts, previous):
    try:
        sample = validate(value, now)
    except ValueError:
        sample = None
    if (sample is None or not 0 <= ts - sample["ts"] <= 20
            or old_ts is not None and sample["ts"] <= old_ts):
        return old_ts, None, None, (None, 0, 0, 0)
    stamp = sample["ts"]
    elapsed = stamp - old_ts if previous is not None and 0 < stamp - old_ts < 20 else 0
    before = json.loads(previous) if elapsed else {}
    after, details = {}, {"active": [], "disconnected": []}
    seconds = drops = 0
    for group in details:
        active = group == "active"
        for key in sample[group]:
            was_active, duration, count = before.get(key, (False, 0, 0))
            if was_active and active:
                duration += elapsed
                seconds += elapsed
            elif was_active:
                count += 1
                drops += 1
            after[key] = (active, duration, count)
            details[group].append((duration, count))
        details[group].sort(reverse=True)
    # Only the single continuity row has aliases. Snapshots have no identifiers.
    return stamp, json.dumps(after), json.dumps(dict(ts=stamp, **details)), (
        len(sample["active"]), elapsed, seconds, drops)


def observe(conn, owner, vm, row, now):
    now = int(now)
    key = (owner, vm)
    prior = conn.execute("""SELECT tick,sampled,rdp_ts,continuity FROM vm_history_state
        WHERE owner=? AND vm=?""", key).fetchone()
    tick, last, rdp_ts, continuity = prior or (now, None, None, None)
    if now < tick:
        return
    hour = now // _HOUR
    if prior and tick // 60 != now // 60:
        # Otherwise SQLite may scan the entire coarse history on each minute change.
        conn.execute("""DELETE FROM vm_history_points INDEXED BY vm_history_fine
                     WHERE owner=? AND vm=? AND fine=1 AND ts<?""",
                     (*key, now - _HOUR))
        conn.execute("DELETE FROM vm_history_points WHERE owner=? AND vm=? AND ts<?", (*key, now - _KEEP))
        conn.execute("DELETE FROM vm_history_hours WHERE owner=? AND vm=? AND hour<?", (*key, hour - 672))
    ts = row.get("ts") if isinstance(row, dict) else None
    if (type(ts) is not int or not 0 < ts <= _MAX_TIME or not 0 <= now - ts <= 45
            or last is not None and ts <= last):
        if prior:
            conn.execute("UPDATE vm_history_state SET tick=?,continuity=NULL WHERE owner=? AND vm=?",
                         (now, *key))
        return

    if now - tick >= 20 or last is None or ts - last >= 20:
        continuity = None
    rdp_ts, continuity, details, totals = _rdp(row.get("rdp"), now, ts, rdp_ts, continuity)
    conn.execute("INSERT OR REPLACE INTO vm_history_state VALUES(?,?,?,?,?,?)",
                 (*key, now, ts, rdp_ts, continuity))
    cpu, ram = _pct(row.get("cpu")), _pct(row.get("ram"))
    disks = row.get("disks")
    usage = [_pct(d) for d in disks] if isinstance(disks, list) and len(disks) <= 32 else []
    disk = max(usage) if usage and None not in usage else None
    uptime = row.get("uptime_s")
    if type(uptime) is not int or not 0 <= uptime <= 2**60:
        uptime = None
    hour = ts // _HOUR
    conn.execute("""INSERT INTO vm_history_hours VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
        ON CONFLICT(owner,vm,hour) DO UPDATE SET
        cpu=cpu+excluded.cpu, nc=nc+excluded.nc, ram=ram+excluded.ram, nr=nr+excluded.nr,
        disk=disk+excluded.disk, nd=nd+excluded.nd,
        peak=CASE WHEN peak IS NULL OR peak<excluded.peak THEN excluded.peak ELSE peak END,
        measured=measured+excluded.measured, active_s=active_s+excluded.active_s, drops=drops+excluded.drops""",
                 (*key, hour, cpu or 0, cpu is not None, ram or 0, ram is not None,
                  disk or 0, disk is not None, *totals))
    # Freeze this hour's running session totals so later events cannot leak into a past view.
    fine = int(last is not None and last // 300 == ts // 300)
    conn.execute("""INSERT INTO vm_history_points
        SELECT owner,vm,?,?,?,?,?,?,?,?,?,peak,measured,active_s,drops
        FROM vm_history_hours WHERE owner=? AND vm=? AND hour=?""",
                 (ts, fine, cpu, ram, disk, uptime, _number(row.get("down_bps"), 10**14),
                  _number(row.get("up_bps"), 10**14), details, *key, hour))


def _means(rows):
    result = {}
    for i, metric in enumerate(("cpu", "ram", "disk")):
        total = sum(row[1 + i * 2] for row in rows)
        count = sum(row[2 + i * 2] for row in rows)
        result[metric] = dict(mean=round(total / count, 2) if count else None, samples=count)
    return result


def describe(conn, owner, vm, now, at=None):
    """Call only after exact owner authorization. No team or overview projection."""
    now = int(now)
    if at is not None and (type(at) is not int or not 0 < at <= now):
        raise ValueError("Expected historical Unix seconds")
    key = (owner, vm)
    target = now if at is None else at
    result = dict(now=now, at=at, previous=None, next=None, jumps={}, snapshot=None,
                  baselines=None, sessions=None)
    state = conn.execute("SELECT tick FROM vm_history_state WHERE owner=? AND vm=?", key).fetchone()
    if not state or state[0] > now:
        return result

    start = now - _KEEP
    row = conn.execute("""SELECT ts,cpu,ram,disk,uptime,down,up,details,peak,measured,active_s,drops
        FROM vm_history_points WHERE owner=? AND vm=? AND ts BETWEEN ? AND ?
        ORDER BY ts DESC LIMIT 1""", (*key, start, target)).fetchone()
    # With no explicit target show the latest stored point, even when reporting has stopped.
    matched = row is not None and (at is None or target - row[0] < 10)
    pivot = row[0] if matched else target
    result["previous"] = conn.execute("""SELECT max(ts) FROM vm_history_points
        WHERE owner=? AND vm=? AND ts>=? AND ts<?""", (*key, start, pivot)).fetchone()[0]
    result["next"] = conn.execute("""SELECT min(ts) FROM vm_history_points
        WHERE owner=? AND vm=? AND ts>=? AND ts>? AND ts<=?""", (*key, start, pivot, now)).fetchone()[0]
    for label, offset in (("hour", _HOUR), ("day", _DAY), ("week", 7 * _DAY)):
        end = pivot - offset
        result["jumps"][label] = conn.execute("""SELECT max(ts) FROM vm_history_points
            WHERE owner=? AND vm=? AND ts BETWEEN ? AND ?""", (*key, max(start, end - 299), end)).fetchone()[0]
    if not matched:
        return result

    ts, cpu, ram, disk, uptime, down, up, details, peak, measured, active_s, drops = row
    result["snapshot"] = dict(ts=ts, cpu=cpu, ram=ram, disk=disk, uptime_s=uptime,
                              down_bps=down, up_bps=up, rdp=json.loads(details) if details else None)
    hour = ts // _HOUR
    prior = conn.execute("""SELECT hour,cpu,nc,ram,nr,disk,nd,peak,measured,active_s,drops
        FROM vm_history_hours WHERE owner=? AND vm=? AND hour>=? AND hour<? ORDER BY hour""",
                         (*key, now // _HOUR - 672, hour)).fetchall()
    result["baselines"] = dict(
        hour=_means([r for r in prior if r[0] % 24 == hour % 24]),
        weekday=_means([r for r in prior if r[0] // 24 < hour // 24 and r[0] // 24 % 7 == hour // 24 % 7]))
    for r in prior:
        if r[0] > hour - 24 and r[7] is not None:
            peak = max(peak or 0, r[7])
            measured += r[8]
            active_s += r[9]
            drops += r[10]
    if peak is not None:
        since = max(0, now // _HOUR - 672, hour - 23) * _HOUR
        result["sessions"] = dict(since=since, peak=peak, observed_s=measured,
                                  active_s=active_s, disconnects=drops)
    return result
