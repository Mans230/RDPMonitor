"""Host network summaries. Connection counts are not process byte accounting."""
import math
import copy
import os
import time
from collections import deque
from datetime import datetime, timedelta
from threading import Lock


def boot_identity():
    """Use the immutable OS-start event, not a drifting wall-clock estimate.

    Microsoft-Windows-Kernel-General event 12 records an OS startup. The BCD
    boot-environment GUID identifies an installation, not a particular boot,
    so it must not be used here. Missing/cleared logs use the conservative
    timestamp fallback. Linux exposes a per-boot identifier directly.
    """
    import subprocess
    import xml.etree.ElementTree as ET
    try:
        if os.name == "nt":
            result = subprocess.run([
                "wevtutil", "qe", "System",
                "/q:*[System[Provider[@Name='Microsoft-Windows-Kernel-General'] and EventID=12]]",
                "/c:1", "/rd:true", "/f:xml", "/uni:true"
            ], capture_output=True, timeout=8, creationflags=0x08000000)
            if result.returncode == 0 and result.stdout.strip():
                event = ET.fromstring(result.stdout)
                system = event.find(".//{*}System")
                if system is not None:
                    record = system.find("{*}EventRecordID")
                    created = system.find("{*}TimeCreated")
                    if record is not None and (record.text or "").isdigit() and created is not None and created.get("SystemTime"):
                        return "windows-start:" + record.text + ":" + created.get("SystemTime")
        elif os.path.isfile("/proc/sys/kernel/random/boot_id"):
            with open("/proc/sys/kernel/random/boot_id") as stream:
                return "linux:" + stream.read().strip()
    except (OSError, ValueError, subprocess.SubprocessError, ET.ParseError):
        pass
    return None


class TrafficLedger:
    """Atomic snapshots pair per-adapter raw baselines with recorded day totals.

    Fresh boots/adapters establish a baseline; pre-observation bytes are never
    assigned to today. Existing aggregate history is retained and flagged.
    """
    def __init__(self, saved, boot, now, boot_id=None):
        if not isinstance(saved, dict):
            raise ValueError("invalid traffic history")
        days = saved.get("days", saved)
        if not isinstance(days, dict):
            raise ValueError("invalid traffic days")
        for day, values in days.items():
            if datetime.strptime(day, "%Y-%m-%d").date().isoformat() != day or not isinstance(values, dict):
                raise ValueError("invalid traffic day")
            if not all(math.isfinite(float(values[k])) and float(values[k]) >= 0 for k in ("down", "up")):
                raise ValueError("invalid traffic totals")
        self.days = {day: {"down": float(values["down"]), "up": float(values["up"])} for day, values in days.items()}
        self.boot = boot
        self.boot_id = boot_id
        self.meta = copy.deepcopy(saved.get("measurement", {}))
        if not self.meta:
            self.meta = {"tracking_since": now, "legacy_history": bool(days), "reset_events": 0,
                         "cross_day_gaps": 0, "legacy_through_date": datetime.fromtimestamp(now).date().isoformat() if days else None}
        # psutil's Windows boot-time estimate varies by fractions of a second
        # across processes. Exact float equality discards a valid saved baseline.
        saved_boot = saved.get("boot")
        same_boot = isinstance(saved_boot, (int, float)) and abs(saved_boot - boot) <= 5
        if saved.get("boot_id") and boot_id:
            same_boot = saved["boot_id"] == boot_id
        self.previous = copy.deepcopy(saved.get("last_nics")) if same_boot else None
        self.last_sample = saved.get("last_sample") if self.previous is not None else None

    def observe(self, counters, now):
        down = up = 0
        for name, value in counters.items():
            previous = (self.previous or {}).get(name)
            if previous is None:
                continue
            sent, recv = value["bytes_sent"] - previous["bytes_sent"], value["bytes_recv"] - previous["bytes_recv"]
            if sent < 0 or recv < 0:
                self.meta["reset_events"] = self.meta.get("reset_events", 0) + 1
                continue
            up += sent; down += recv
        today = datetime.fromtimestamp(now).date().isoformat()
        if self.last_sample and now - self.last_sample > 90 and datetime.fromtimestamp(self.last_sample).date().isoformat() != today:
            self.meta["cross_day_gaps"] = self.meta.get("cross_day_gaps", 0) + 1
        record = self.days.setdefault(today, {"down": 0.0, "up": 0.0})
        record["down"] += down / 1024**2; record["up"] += up / 1024**2
        for day in sorted(self.days)[:-95]:
            del self.days[day]
        if self.meta.get("legacy_through_date") and all(day > self.meta["legacy_through_date"] for day in self.days):
            self.meta["legacy_history"] = False
        self.previous, self.last_sample = copy.deepcopy(counters), now
        return down, up

    def snapshot(self):
        return copy.deepcopy({"days": self.days, "boot": self.boot, "boot_id": self.boot_id, "last_nics": self.previous,
                              "last_sample": self.last_sample, "measurement": self.meta})


def usage_summary(days, quota_gib=0, reset_day=1, today=None):
    today = today or datetime.now().date()
    reset_day = min(28, max(1, int(reset_day or 1)))
    first = today.replace(day=reset_day)
    if first > today:
        first = (today.replace(day=1) - timedelta(days=1)).replace(day=reset_day)
    end = (first.replace(day=28) + timedelta(days=4)).replace(day=reset_day)
    records = []
    for day, rec in (days or {}).items():
        try:
            date = datetime.strptime(day, "%Y-%m-%d").date()
            if date.isoformat() != day or date > today:
                continue
            down, up = float(rec["down"]), float(rec["up"])
            if not all(math.isfinite(v) and v >= 0 for v in (down, up)):
                continue
            records.append({"date": day, "down": round(down * 1024**2), "up": round(up * 1024**2)})
        except (TypeError, ValueError, KeyError, OverflowError):
            continue
    records = sorted(records, key=lambda r: r["date"])[-95:]
    def totals(start):
        rows = [r for r in records if r["date"] >= start.isoformat()]
        down, up = sum(r["down"] for r in rows), sum(r["up"] for r in rows)
        return {"down": down, "up": up, "total": down + up}
    quota = max(0, float(quota_gib or 0)) * 1024**3
    cycle = totals(first)
    return {"today": totals(today), "seven_days": totals(today - timedelta(days=6)),
            "thirty_days": totals(today - timedelta(days=29)), "cycle": cycle,
            "cycle_start": first.isoformat(), "cycle_end": end.isoformat(),
            "reset_day": reset_day, "quota_bytes": round(quota),
            "quota_percent": cycle["total"] / quota * 100 if quota else None,
            "quota_remaining": max(0, round(quota) - cycle["total"]) if quota else None,
            "days": records, "server_date": today.isoformat(),
            "recorded_start": records[0]["date"] if records else None,
            "scope": "All adapters, all Windows users. Includes internal/tunnel traffic; may count the same transfer on multiple adapters."}


def adapter_rates(previous, current, seconds):
    result = {}
    for name, cur in current.items():
        old = previous.get(name)
        if old is None or seconds <= 0:
            result[name] = {"up": None, "down": None, "reset": False}
            continue
        reset = any(cur[key] < old.get(key, 0) for key in ("bytes_sent", "bytes_recv"))
        result[name] = {"up": None if reset else (cur["bytes_sent"] - old["bytes_sent"]) / seconds,
                        "down": None if reset else (cur["bytes_recv"] - old["bytes_recv"]) / seconds,
                        "reset": reset}
    return result


class NetworkHistory:
    """Recent whole-host counter deltas, independent of the persistent billing ledger."""

    def __init__(self, retention_seconds=300, max_points=300, max_sample_gap=8):
        self._points = deque(maxlen=max_points)
        self._retention = retention_seconds
        self._max_sample_gap = max_sample_gap
        self._lock = Lock()
        self._previous = None
        self._sampled_at = None
        self._monotonic_at = None
        self._status = "warming_up"
        self._session_start = None
        self._session_down = 0
        self._session_up = 0
        self._adapters = []

    def observe(self, counters, *, sampled_at=None, monotonic_at=None):
        """Record one counter read, or pass None when the existing sampler fails."""
        sampled_at = time.time() if sampled_at is None else sampled_at
        monotonic_at = time.monotonic() if monotonic_at is None else monotonic_at
        try:
            current = {name: (row["bytes_sent"], row["bytes_recv"]) for name, row in (counters or {}).items()}
        except (AttributeError, KeyError, TypeError):
            current = {}
        if any(type(value) is not int or value < 0 for pair in current.values() for value in pair):
            current = {}
        with self._lock:
            previous = self._previous
            start = self._sampled_at
            elapsed = monotonic_at - self._monotonic_at if start is not None else None
            self._previous = current
            self._sampled_at = sampled_at
            self._monotonic_at = monotonic_at
            if self._session_start is None:
                self._session_start = sampled_at
            self._adapters = [{"name": name, "up": None, "down": None, "reset": False} for name in current]

            if start is not None and sampled_at <= start:
                self._points.clear()
                self._session_start = sampled_at
                self._session_down = 0
                self._session_up = 0
            self._prune(sampled_at)

            if not current:
                self._status = "unavailable"
            elif elapsed is None:
                self._status = "warming_up"
            elif elapsed <= 0 or sampled_at <= start or abs(sampled_at - start - elapsed) > 1:
                self._status = "clock_changed"
            elif not previous:
                self._status = "warming_up"
            elif elapsed > self._max_sample_gap:
                self._status = "sampling_gap"
            elif current.keys() != previous.keys():
                self._status = "adapters_changed"
            else:
                deltas = {name: (sent - previous[name][0], recv - previous[name][1])
                          for name, (sent, recv) in current.items()}
                reset_names = {name for name, (sent, recv) in deltas.items() if sent < 0 or recv < 0}
                if reset_names:
                    self._status = "counter_reset"
                    self._adapters = [{"name": name, "up": None, "down": None, "reset": name in reset_names}
                                      for name in current]
                else:
                    self._status = "measured"
                    down_bytes = sum(recv for _, recv in deltas.values())
                    up_bytes = sum(sent for sent, _ in deltas.values())
                    self._session_down += down_bytes
                    self._session_up += up_bytes
                    self._adapters = [{"name": name, "up": sent / elapsed, "down": recv / elapsed, "reset": False}
                                      for name, (sent, recv) in deltas.items()]
                    self._points.append({"start": start, "t": sampled_at, "seconds": elapsed,
                                         "down_bytes": down_bytes, "up_bytes": up_bytes})

    def _prune(self, as_of):
        cutoff = as_of - self._retention
        while self._points and self._points[0]["start"] < cutoff:
            self._points.popleft()

    def snapshot(self, *, now=None, monotonic_now=None, since=None):
        """Return a JSON-ready copy, aging the chart even if the sampler stops."""
        with self._lock:
            now = time.time() if now is None else now
            monotonic_now = time.monotonic() if monotonic_now is None else monotonic_now
            as_of = self._sampled_at if self._sampled_at is not None else now
            status = self._status
            if self._monotonic_at is not None:
                age = monotonic_now - self._monotonic_at
                if age > self._max_sample_gap:
                    status = "stale"
                    as_of += age
            self._prune(as_of)
            session = None if self._session_start is None else {
                "start": self._session_start,
                "down_bytes": self._session_down,
                "up_bytes": self._session_up,
            }
            adapters = [dict(row) if status == "measured" else {**row, "up": None, "down": None}
                        for row in self._adapters]
            points = [dict(point) for point in self._points
                      if since is None or point["t"] > since]
            return {"sampled_at": self._sampled_at, "as_of": as_of, "status": status,
                    "session": session, "adapters": adapters, "points": points}
