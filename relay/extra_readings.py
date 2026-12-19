"""One optional, low-frequency reading beside the regular Windows sample."""
import json
import os
from threading import Thread
import time

import app_watch
import vm_history
import vm_inventory
import watch_recovery


def encode(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), allow_nan=False).encode("utf-8")


def collect():
    """Never let an unavailable optional source stop the primary publisher."""
    values = {}
    for key, read in (("watchdog", app_watch.read), ("inventory", vm_inventory.read),
                      ("rdp", vm_history.sessions)):
        if key == "rdp" and os.environ.get("RDPMONITOR_RDP_STATS") != "1":
            continue
        try:
            value = read()
            if value is not None:
                encode(value)
                values[key] = value
        except Exception:
            continue
    if "watchdog" in values:
        try:
            recovery = watch_recovery.read(values["watchdog"])
            if recovery is not None:
                encode(recovery)
                values["recovery"] = recovery
        except Exception:
            pass
    return dict(at=int(time.time()), **values) if values else None


class Collector:
    """Started only by the two actual monitoring entry points, never by setup."""
    def __init__(self):
        self.latest = None
        self.sent = None

    def start(self):
        Thread(target=self._run, daemon=True, name="optional-readings").start()
        return self

    def _run(self):
        while True:
            self.latest = collect()
            time.sleep(10)

    def attach(self, body):
        frame = self.latest
        if not frame or frame is self.sent or abs(body["ts"] - frame["at"]) > 30:
            return
        # The proxy already caps publishers at 16 KiB. Preserve the ordinary
        # sample even when many mounted disks leave little room in a request.
        selected = {"at": frame["at"]}
        for key in ("watchdog", "recovery", "rdp", "inventory"):
            if key not in frame or (key == "recovery" and "watchdog" not in selected):
                continue
            candidate = {**selected, key: frame[key]}
            if len(encode(dict(body, diagnostics=candidate))) <= 16384:
                selected = candidate
        if len(selected) > 1:
            body["diagnostics"] = selected
        self.sent = frame


def validate(value, now):
    if value is None:
        return None
    if (type(value) is not dict or set(value) - {"at", "watchdog", "inventory", "recovery", "rdp"}
            or type(value.get("at")) is not int or not -10 <= now-value["at"] <= 60):
        raise ValueError("Invalid supplemental reading")
    result = {"at": min(value["at"], int(now))}
    for key, module in (("watchdog", app_watch), ("recovery", watch_recovery),
                        ("inventory", vm_inventory), ("rdp", vm_history)):
        if value.get(key) is not None:
            result[key] = module.validate(value[key], now)
    if result.get("recovery") and not result.get("watchdog"):
        raise ValueError("Recovery requires a monitored target")
    return result
