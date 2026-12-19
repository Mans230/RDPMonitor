"""Local Windows sampler only. The relay may call validate(), never read(), on uploads."""
import ctypes
from ctypes.wintypes import BOOL, DWORD, HANDLE, LPCWSTR, WORD
import json
import os
import re
import stat
from threading import Lock, Thread
import time

import app_watch


_ROOT = app_watch._ROOT
_ID = re.compile(r"[a-z0-9][a-z0-9_-]{0,31}")
_SERVICE = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")
_RESULTS = {"reserved", "requested", "failed", "skipped", "manual", "notice_failed"}
_DAY = 86400
_LIMIT = 16384
_HISTORY = 8


def _check(valid):
    if not valid:
        raise ValueError("Invalid watchdog recovery data")


def _stamp(value, now):
    return type(value) is int and 0 < value <= min(now, 253402300799)


def _identifier(value):
    return type(value) is str and _ID.fullmatch(value)


def validate(value, now):
    """Only bounded, newest-first historical facts can cross the wire."""
    if value is None:
        return None
    _check(type(value) is dict and value.keys() == {"history"})
    rows = value["history"]
    _check(type(rows) is list and len(rows) <= _HISTORY)
    history = []
    for row in rows:
        _check(type(row) is dict and row.keys() == {"id", "at", "result"})
        _check(_identifier(row["id"]) and _stamp(row["at"], now))
        _check(type(row["result"]) is str and row["result"] in _RESULTS)
        history.append(dict(row))
        now = row["at"]
    return {"history": history}


def _unique(pairs):
    obj = dict(pairs)
    _check(len(obj) == len(pairs))
    return obj


def _load(stream):
    data = stream.read(_LIMIT + 1)
    _check(len(data) <= _LIMIT)
    obj = json.loads(data.decode("utf-8-sig"), object_pairs_hook=_unique)
    _check(type(obj) is dict)
    return obj


def _private_file(name):
    # The installer protects the local code directory. Do not follow a link
    # to a different trust boundary or write through hard-linked state.
    _check(_ROOT.is_absolute() and not _ROOT.drive.startswith("\\"))
    for directory in (*reversed(_ROOT.parents), _ROOT):
        _check(not getattr(directory.lstat(), "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT)
    path = _ROOT / name
    info = path.lstat()
    _check(stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and info.st_size <= _LIMIT
           and not getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT)
    return path


def _policy(targets):
    with _private_file("watch-recovery.json").open("rb") as stream:
        policy = _load(stream)
    _check(policy.keys() == {"enabled", "cooldown_s", "attempts_per_day", "services", "notify_apps"})
    _check(policy["enabled"] is True)
    cooldown, maximum = policy["cooldown_s"], policy["attempts_per_day"]
    _check(type(cooldown) is int and 300 <= cooldown <= _DAY)
    _check(type(maximum) is int and 1 <= maximum <= 3)
    services, apps = policy["services"], policy["notify_apps"]
    _check(type(services) is dict and type(apps) is list and 1 <= len(services) + len(apps) <= 8)
    _check(all(_identifier(key) for key in [*services, *apps]))
    _check(len(set(services).union(apps)) == len(services) + len(apps))
    _check(all(type(name) is str and _SERVICE.fullmatch(name) for name in services.values()))
    _check(len({name.lower() for name in services.values()}) == len(services))
    _check(targets and targets == app_watch._settings())
    watched = {row["id"]: row for row in targets}
    for key, name in services.items():
        _check(key in watched and watched[key]["type"] == "service" and watched[key]["name"] == name)
    _check(all(key in watched and watched[key]["type"] == "app" for key in apps))
    return policy


def _lock_file(stream):
    # Held until close, across the durable reservation AND the outcome.
    if os.name == "nt":
        import msvcrt
        msvcrt.locking(stream.fileno(), msvcrt.LK_NBLCK, 1)
    else:  # Synthetic filesystem tests on non-Windows CI.
        import fcntl
        fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)


def _state(stream, now):
    state = _load(stream)
    _check(state.keys() == {"attempts", "history"})
    validate({"history": state["history"]}, now)
    ledger = state["attempts"]
    _check(type(ledger) is dict and len(ledger) <= 64)
    for key, times in list(ledger.items()):
        _check((_SERVICE.fullmatch(key) and key == key.lower()) or
               (key.startswith("@") and _identifier(key[1:])))
        _check(type(times) is list and 1 <= len(times) <= 3 and
               all(_stamp(t, now) for t in times) and
               all(b - a >= 300 for a, b in zip(times, times[1:])))
        recent = [t for t in times if now - t < _DAY]
        if recent:
            ledger[key] = recent
        else:
            del ledger[key]
    return state


def _save(stream, state):
    data = json.dumps(state, separators=(",", ":")).encode("ascii")
    _check(len(data) <= _LIMIT)
    stream.seek(0)
    _check(stream.write(data) == len(data))
    stream.truncate()
    stream.flush()
    os.fsync(stream.fileno())


def _windows():
    # Bind pointer-sized handles explicitly. No executable, arguments, or
    # remote manager name can be supplied by either the policy or the sample.
    api = ctypes.WinDLL("advapi32.dll", winmode=0x800)  # LOAD_LIBRARY_SEARCH_SYSTEM32
    signatures = (
        (api.OpenSCManagerW, HANDLE, LPCWSTR, LPCWSTR, DWORD),
        (api.OpenServiceW, HANDLE, HANDLE, LPCWSTR, DWORD),
        (api.QueryServiceStatus, BOOL, HANDLE, ctypes.POINTER(DWORD)),
        (api.StartServiceW, BOOL, HANDLE, DWORD, ctypes.POINTER(LPCWSTR)),
        (api.CloseServiceHandle, BOOL, HANDLE),
        (api.RegisterEventSourceW, HANDLE, LPCWSTR, LPCWSTR),
        (api.ReportEventW, BOOL, HANDLE, WORD, WORD, DWORD, HANDLE, WORD, DWORD, ctypes.POINTER(LPCWSTR), HANDLE),
        (api.DeregisterEventSource, BOOL, HANDLE),
    )
    for function, result, *args in signatures:
        function.argtypes, function.restype = args, result
    return api


def _start(name, permitted):
    api = _windows()
    manager = api.OpenSCManagerW(None, None, 1)  # SC_MANAGER_CONNECT
    if not manager:
        return "failed"
    try:
        service = api.OpenServiceW(manager, name, 0x04 | 0x10)  # QUERY_STATUS | START
        if not service:
            return "failed"
        try:
            status = (DWORD * 7)()  # SERVICE_STATUS
            if not api.QueryServiceStatus(service, status):
                return "failed"
            if status[0] not in (0x10, 0x20) or status[1] != 1 or not permitted():
                return "skipped"  # Require ordinary Win32 service and SERVICE_STOPPED.
            return "requested" if api.StartServiceW(service, 0, None) else "failed"
        finally:
            api.CloseServiceHandle(service)
    finally:
        api.CloseServiceHandle(manager)


def _notify(key, permitted):
    api = _windows()
    source = api.RegisterEventSourceW(None, "RDPMonitor")
    if not source:
        return "notice_failed"
    try:
        message = (LPCWSTR * 1)(f"Watched app {key} stopped. Check and reopen it in the desktop session.")
        if not permitted():
            return "notice_failed"
        ok = api.ReportEventW(source, 2, 0, 1001, None, 1, 0, message, None)
        return "manual" if ok else "notice_failed"
    finally:
        api.DeregisterEventSource(source)


def _enabled():
    return os.name == "nt" and os.environ.get("RDPMONITOR_WATCH_RECOVERY") == "1"


def _recover(snapshot, targets):
    policy = _policy(targets)

    def permitted():
        # A query or disk write can block while the operator revokes permission,
        # the sampler observes a restart, or the reading becomes stale.
        return (policy == _policy(targets) and app_watch.local_targets(snapshot) == targets
                and _enabled() and 0 <= int(time.time()) - snapshot["at"] <= app_watch._RECOVERY_AGE)

    with _private_file("watch-recovery.state.json").open("r+b") as stream:
        _lock_file(stream)
        state = _state(stream, int(time.time()))
        ledger, history = state["attempts"], state["history"]
        for item in snapshot["items"]:
            if item["status"] != "stopped":
                continue
            key, kind = item["id"], item["type"]
            service = policy["services"].get(key)
            if kind == "service" and service:
                target = service.lower()
            elif kind == "app" and key in policy["notify_apps"]:
                target = "@" + key
            else:
                continue
            now = int(time.time())
            times = ledger.get(target, [])
            if (len(times) >= policy["attempts_per_day"] or
                    (times and now - times[-1] < policy["cooldown_s"])):
                continue
            _check(permitted() and (not history or now >= history[0]["at"]))
            _check(target in ledger or len(ledger) < 64)
            ledger[target] = [*times, now]
            row = dict(id=key, at=now, result="reserved")
            history.insert(0, row)
            del history[_HISTORY:]
            _save(stream, state)  # A crash or uncertain outcome consumes the attempt.
            _check(permitted())
            try:
                row["result"] = _start(service, permitted) if service else _notify(key, permitted)
            except OSError:
                row["result"] = "failed" if service else "notice_failed"
            _save(stream, state)
        selected = set(policy["services"]).union(policy["notify_apps"])
        return validate({"history": [row for row in history if row["id"] in selected]}, int(time.time()))


_guard = Lock()
_worker = None
_last_sample = None
_cache = None


def _run(snapshot, targets):
    global _cache
    try:
        result = _recover(snapshot, targets)
    except (OSError, ValueError, RecursionError, ctypes.ArgumentError):
        result = None
    with _guard:
        _cache = result


def read(watchdog):
    """Schedule local work once per observation. Return the last completed history."""
    global _worker, _last_sample, _cache
    if not _enabled() or watchdog is None:
        return None
    now = int(time.time())
    try:
        snapshot = app_watch.validate(watchdog, now)
        at = snapshot["at"]
        _check(now - at <= app_watch._RECOVERY_AGE)
        targets = app_watch.local_targets(snapshot)
        _check(targets)
        with _guard:
            if _last_sample is not None and at < _last_sample:
                _cache = None
                return None
            result = validate(_cache, now)
            if at != _last_sample and (_worker is None or not _worker.is_alive()):
                _worker = Thread(target=_run, args=(snapshot, targets), daemon=True, name="watch-recovery")
                _worker.start()
                _last_sample = at
            if result is not None:
                active = {item["id"]: item["type"] for item in snapshot["items"]}
                result["history"] = [row for row in result["history"] if row["id"] in active
                                     and (row["result"] == "reserved" or
                                          (row["result"] in {"manual", "notice_failed"}) ==
                                          (active[row["id"]] == "app"))]
            return result
    except (RuntimeError, ValueError):
        return None
