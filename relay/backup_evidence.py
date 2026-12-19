"""Read-only, opt-in RDPMonitor backup evidence for the two Windows samplers."""
from datetime import datetime
import json
import os
from pathlib import Path
import stat
import time


_TIMES = ("last_success", "last_failure", "last_drill")
_MAX_BYTES = 64 * 1024
_cache = None


def validate(value, now):
    """Validate the wire format independently of the publisher's filesystem."""
    if value is None:
        return None
    if type(value) is not dict or value.keys() - (*_TIMES, "drill_ok"):
        raise ValueError("Invalid backup fields")
    result = {}
    for key in _TIMES:
        stamp = value.get(key)
        if stamp is not None and (type(stamp) is not int or not 0 < stamp <= now):
            raise ValueError("Invalid backup timestamp")
        result[key] = stamp
    ok = value.get("drill_ok")
    if (ok is not None and type(ok) is not bool) or (ok is None) != (result["last_drill"] is None):
        raise ValueError("Invalid drill evidence")
    result["drill_ok"] = ok
    return result if any(result.values()) else None


def _unique(pairs):
    obj = dict(pairs)
    if len(obj) != len(pairs):
        raise ValueError("Duplicate evidence key")
    return obj


def _invalid_constant(_):
    raise ValueError("Invalid JSON number")


def _load(path):
    try:
        info = path.lstat()
        if (not stat.S_ISREG(info.st_mode) or info.st_size > _MAX_BYTES
                or getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT):
            return {}
        with path.open("rb") as stream:
            data = stream.read(_MAX_BYTES + 1)
        if len(data) <= _MAX_BYTES:
            obj = json.loads(data.decode("utf-8"), object_pairs_hook=_unique,
                             parse_constant=_invalid_constant)
            if isinstance(obj, dict):
                return obj
    except (OSError, ValueError, RecursionError):
        pass
    return {}


def _epoch(value, now):
    # Worker JSON uses time.time(), which normally has fractional seconds.
    if type(value) in (int, float) and 1 <= value <= now:
        return int(value)
    return None


def _local(value, separator, now):
    # The scheduler writes local wall time to the second, without a UTC offset.
    if not isinstance(value, str) or len(value) != 19 or value[10] != separator:
        return None
    try:
        stamp = datetime.fromisoformat(value).timestamp()
        if datetime.fromtimestamp(stamp).isoformat(sep=separator) == value:
            return _epoch(stamp, now)
    except (ValueError, OSError, OverflowError):
        pass
    return None


def _collect(root, now):
    run = _load(root / "logs" / "last_run.json")
    success = _local(run.get("last_success"), "T", now)
    # The ZIP result precedes final cancellation checks. Only the scheduler
    # records confirmed success. A partial ZIP signals failure to its monitor.
    result = _load(root / "control" / "last_result.json")
    failure = None
    if result.get("status") == "partial":
        failure = _local(result.get("time"), " ", now)
    # status.json's updated time changes on config refresh. The manual
    # completion record is stable, but its generic error includes busy/cancelled.
    progress = _load(root / "control" / "progress.json")
    if (progress.get("kind") == "manual" and progress.get("state") == "error"
            and progress.get("message") in ("Finished (error)", "Finished (partial)")):
        ended = _epoch(progress.get("updated"), now)
        if ended and (failure is None or ended > failure):
            failure = ended

    drill = _load(root / "logs" / "last_drill.json")
    status = drill.get("status")
    checked = _epoch(drill.get("ts"), now) if status in ("ok", "error") else None
    return validate(dict(last_success=success, last_failure=failure, last_drill=checked,
                         drill_ok=status == "ok" if checked else None), now)


def read():
    """Cache only sanitized data (including unavailable evidence) for one minute."""
    global _cache
    directory = os.environ.get("RDPMONITOR_BACKUP_DIR")
    if not directory:
        _cache = None
        return None
    root = Path(directory)
    if not root.is_absolute() or root.drive.startswith("\\\\"):
        return None
    tick = time.monotonic()
    if _cache is None or _cache[0] != root or tick >= _cache[1]:
        _cache = (root, tick + 60, _collect(root, time.time()))
    return _cache[2].copy() if _cache[2] else None
