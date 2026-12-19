"""Opt-in local Windows observations. The wire validator never samples the host."""
from collections import deque
from copy import deepcopy
from dataclasses import dataclass, field
import json
from pathlib import Path
import re
import stat
from threading import Lock
import time


_HERE = Path(__file__).absolute().parent
# The account publisher replaces runtime/Lib during repair. Settings live
# beside windows_account.py or google_monitor.py in the protected install root.
_ROOT = _HERE
if _HERE.name.lower() == "lib" and _HERE.parent.name.lower() == "runtime":
    _ROOT = _HERE.parent.parent
_PERIOD = 30
_MAX_GAP = 90
_RECOVERY_AGE = 60
_MAX_FILE = 16 * 1024
_MAX_MB = 2 ** 30
_PUBLIC = {"id", "label", "type"}
_FIELDS = _PUBLIC | {"status", "uptime_s", "cpu", "memory_mb", "exits", "growth", "over_budget"}
_lock = Lock()
_cache = None
_history = {}


def _number(value, maximum):
    return type(value) in (int, float) and 0 <= value <= maximum


def _letter_or_digit(c):
    # Match the Android label parser, including non-ASCII decimal digits.
    return c.isalpha() or c.isdecimal()


def _items(items):
    if type(items) is not list or not 1 <= len(items) <= 8:
        raise ValueError("Invalid watch list")
    seen = set()
    for item in items:
        if type(item) is not dict:
            raise ValueError("Invalid watch item")
        key, label = item.get("id"), item.get("label")
        if (type(key) is not str or not re.fullmatch(r"[a-z0-9][a-z0-9_-]{0,31}", key)
                or key in seen or item.get("type") not in ("app", "service")
                or type(label) is not str or not 1 <= len(label) <= 32 or label != label.strip()
                or not _letter_or_digit(label[0]) or not all(_letter_or_digit(c) or c in " _-" for c in label)
                or len(json.dumps(label)) > 194):
            raise ValueError("Invalid watch identity")
        seen.add(key)
    return items


def validate(value, now):
    """Return a detached, bounded wire snapshot or reject the entire section."""
    if value is None:
        return None
    if (type(value) is not dict or value.keys() != {"at", "items"}
            or type(value["at"]) is not int or not 0 < value["at"] <= min(now, 253402300799)
            or now - value["at"] > _MAX_GAP):
        raise ValueError("Invalid watch snapshot")
    result = dict(at=value["at"], items=[])
    for item in _items(value["items"]):
        if (item.keys() - {"downtime_s", "budget_checked"} != _FIELDS
                or item["status"] not in ("running", "stopped", "unknown")):
            raise ValueError("Invalid watch fields")
        if "downtime_s" in item and (item["status"] != "stopped" or type(item["downtime_s"]) is not int
                                     or not 0 <= item["downtime_s"] <= value["at"]):
            raise ValueError("Invalid stopped interval")
        uptime, cpu, memory = item["uptime_s"], item["cpu"], item["memory_mb"]
        if "budget_checked" in item and (item["budget_checked"] is not True
                                        or (cpu is None) == (memory is None)):
            raise ValueError("Invalid single-counter budget evidence")
        if ((uptime is not None and (type(uptime) is not int or not 0 <= uptime <= value["at"]))
                or (cpu is not None and not _number(cpu, 100))
                or (memory is not None and not _number(memory, _MAX_MB))
                or type(item["exits"]) is not int or not 0 <= item["exits"] <= 3600 // _PERIOD
                or type(item["growth"]) is not bool or type(item["over_budget"]) is not bool
                or (item["status"] != "running" and (uptime, cpu, memory) != (None, None, None))
                or (item["growth"] and memory is None)
                or (item["over_budget"] and cpu is None and memory is None)):
            raise ValueError("Invalid watch readings")
        result["items"].append(item.copy())
    if len(json.dumps(result, separators=(",", ":"))) > 3500:
        raise ValueError("Watch snapshot too large")
    return result


def _unique(pairs):
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("Duplicate setting")
    return result


def _settings():
    path = _ROOT / "app-watch.json"
    try:
        if not _ROOT.is_absolute() or _ROOT.drive.startswith("\\\\"):
            return []
        for directory in (*reversed(_ROOT.parents), _ROOT):
            if getattr(directory.lstat(), "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT:
                return []
        info = path.lstat()
        if (not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or info.st_size > _MAX_FILE
                or getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT):
            return []
        with path.open("rb") as stream:
            raw = stream.read(_MAX_FILE + 1)
        if len(raw) > _MAX_FILE:
            return []
        config = json.loads(raw.decode("utf-8-sig"), object_pairs_hook=_unique)
        if (type(config) is not dict or config.keys() != {"enabled", "items"}
                or config["enabled"] is not True):
            return []
        items = _items(config["items"])
        targets = set()
        for item in items:
            name = item.get("name")
            if (item.keys() - (_PUBLIC | {"name", "cpu_pct", "memory_mb"})
                    or type(name) is not str or not 1 <= len(name) <= 128 or name != name.strip()
                    or not name[0].isalnum() or not all(c.isalnum() or c in " ._$()-" for c in name)
                    or (item["type"] == "app" and not name.lower().endswith(".exe"))
                    or (item["type"], name.casefold()) in targets):
                return []
            targets.add((item["type"], name.casefold()))
            for key, limit in (("cpu_pct", 100), ("memory_mb", _MAX_MB)):
                if key in item and (not _number(item[key], limit) or not item[key]):
                    return []
        return items
    except (OSError, ValueError, RecursionError):
        return []


def _provider():
    import psutil
    return psutil


def _applications(api, names):
    matches = {name: [] for name in names}
    complete = True
    try:
        # Fresh handles avoid reusing cached process names after PID recycling.
        for pid in api.pids():
            try:
                proc = api.Process(pid)
                name = proc.name()
                if not name:
                    complete = False
                    continue
                name = name.casefold()
            except api.NoSuchProcess:
                continue
            except (api.Error, OSError, ValueError):
                complete = False
                continue
            if name in matches and len(matches[name]) <= 128:
                matches[name].append(proc)
    except (api.Error, OSError, ValueError):
        complete = False
    result = {}
    for name, group in matches.items():
        status = "running" if group else "stopped" if complete else "unknown"
        result[name] = status, group if complete and len(group) <= 128 else []
    return result


def _service(api, name):
    try:
        service = api.win_service_get(name)
        status = service.status()
    except (api.Error, OSError, ValueError, AttributeError):
        return "unknown", []
    if status != "running":
        return ("stopped" if status == "stopped" else "unknown"), []
    try:
        pid = service.pid()
        if pid:
            return "running", [api.Process(pid)]
    except (api.Error, OSError, ValueError):
        pass
    return "running", []


def _metrics(api, group, now):
    if not group:
        return None, None, None, None
    identities = set()
    seconds = rss = 0
    for proc in group:
        try:
            started = proc.create_time()
            if not _number(started, now) or not started:
                return None, None, None, None
            identities.add((proc.pid, started))
            if rss is not None:
                try:
                    size = proc.memory_info().rss
                    rss = rss + size if _number(size, _MAX_MB * 2**20) else None
                except (api.Error, OSError, ValueError, AttributeError):
                    rss = None
            if seconds is not None:
                try:
                    times = proc.cpu_times()
                    if _number(times.user, 2**53) and _number(times.system, 2**53):
                        seconds += times.user + times.system
                    else:
                        seconds = None
                except (api.Error, OSError, ValueError, AttributeError):
                    seconds = None
            if not proc.is_running():
                return None, None, None, None
        except (api.Error, OSError, ValueError):
            return None, None, None, None
    memory = round(rss / 2**20, 2) if _number(rss, _MAX_MB * 2**20) else None
    uptime = int(now - min(start for _, start in identities))
    return identities, uptime, seconds, memory


@dataclass
class _History:
    tick: float = 0
    status: str = "unknown"
    identities: set | None = None
    seconds: float | None = None
    stopped_since: float | None = None
    exits: deque = field(default_factory=deque)
    sizes: deque = field(default_factory=deque)

    def observe(self, target, tick, cores, status, identities, uptime, seconds, memory):
        elapsed = tick - self.tick
        recent = 0 < elapsed <= _MAX_GAP
        same = recent and identities is not None and identities == self.identities
        if status != "stopped":
            self.stopped_since = None
        elif not recent or self.stopped_since is None:
            self.stopped_since = tick
        if recent and self.status == "running" and (
                status == "stopped" or (identities and self.identities and identities.isdisjoint(self.identities))):
            self.exits.append(tick)
        while self.exits and tick - self.exits[0] >= 3600:
            self.exits.popleft()

        cpu = None
        if (same and cores and seconds is not None and self.seconds is not None
                and seconds >= self.seconds):
            cpu = round(min(100, 100 * (seconds - self.seconds) / (elapsed * cores)), 2)
        if not same or memory is None or (self.sizes and memory < self.sizes[-1][1]):
            self.sizes.clear()
        growth = False
        if identities and memory is not None:
            self.sizes.append((tick, memory))
            while len(self.sizes) > 1 and tick - self.sizes[1][0] >= 300:
                self.sizes.popleft()
            start, baseline = self.sizes[0]
            if tick - start >= 300 and memory - baseline >= max(64, baseline * .25):
                sizes = [size for _, size in self.sizes]
                growth = sum(b > a for a, b in zip(sizes, sizes[1:])) >= 5
        self.tick, self.status = tick, status
        self.identities, self.seconds = identities, seconds
        over = ((cpu is not None and cpu > target.get("cpu_pct", 100))
                or (memory is not None and memory > target.get("memory_mb", _MAX_MB)))
        row = dict(id=target["id"], label=target["label"], type=target["type"], status=status,
                   uptime_s=uptime, cpu=cpu, memory_mb=memory, exits=len(self.exits),
                   growth=growth, over_budget=over)
        # A missing unrelated counter does not invalidate a single configured limit.
        if ((cpu is None and memory is not None and "memory_mb" in target and "cpu_pct" not in target)
                or (memory is None and cpu is not None and "cpu_pct" in target and "memory_mb" not in target)):
            row["budget_checked"] = True
        if self.stopped_since is not None:
            row["downtime_s"] = int(tick - self.stopped_since)
        return row


def _collect(items, tick, now):
    api = _provider()
    names = {item["name"].casefold() for item in items if item["type"] == "app"}
    apps = _applications(api, names) if names else {}
    try:
        cores = api.cpu_count()
    except (api.Error, OSError, ValueError):
        cores = None
    current = {}
    rows = []
    for target in items:
        name = target["name"]
        key = (target["id"], target["type"], name.casefold())
        state = current[key] = _history.get(key) or _History()
        status, group = (apps[name.casefold()] if target["type"] == "app" else _service(api, name))
        rows.append(state.observe(target, tick, cores, status, *_metrics(api, group, now)))
    _history.clear()
    _history.update(current)
    return validate(dict(at=int(now), items=rows), now)


def read():
    """Sample at most every 30 seconds. No files are created or modified."""
    global _cache
    with _lock:
        tick, now = time.monotonic(), time.time()
        if _cache is not None:
            then, snapshot, _ = _cache
            if tick < then or (snapshot and now < snapshot["at"]):
                _history.clear()
            elif tick - then < _PERIOD and (not snapshot or now - snapshot["at"] <= _MAX_GAP):
                return deepcopy(snapshot)
            # A normal sampling gap breaks continuity in _History.observe.
            # Preserve interruptions still inside the rolling hour.
        _cache = None  # Invalidate the previous observation even if sampling fails.
        items = _settings()
        try:
            snapshot = _collect(items, tick, now) if items else None
        except (ImportError, OSError, ValueError, OverflowError):
            snapshot = None
        if snapshot is None or not 0 <= time.time() - snapshot["at"] <= _RECOVERY_AGE:
            _history.clear()
            snapshot = None
        _cache = tick, snapshot, items
        return deepcopy(snapshot)


def local_targets(snapshot):
    """Bind recovery to this sampler's latest observation and local configuration."""
    with _lock:
        if _cache is None or snapshot is None:
            return None
        tick, current, items = _cache
        if current != snapshot or not 0 <= time.monotonic() - tick <= _RECOVERY_AGE:
            return None
        return deepcopy(items)
