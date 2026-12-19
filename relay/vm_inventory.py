"""Opt-in local Windows observations. No relay input reaches a platform reader."""
import ctypes
import json
import os
import re
import subprocess
import sys
import threading
import time
from copy import deepcopy

_LIMIT = 6200
_REFRESH = 300
MAX_AGE = 900
_MAX_CERTS = 8
_MAX_APPS = 32
_LAST_SECOND = 253402300799
_VERSION = re.compile(r"[0-9]{1,8}(?:\.[0-9]{1,8}){0,5}")
# Never publish arbitrary DisplayName strings. Include common machine-wide
# software and let the operator select additional products by local slot.
_PRODUCTS = (
    "7-Zip", "Adobe Acrobat", "Adobe Acrobat Reader", "AnyDesk", "Brave",
    "Citrix Workspace", "Docker Desktop", "FileZilla Client", "Git", "Google Chrome",
    "Google Drive", "KeePass", "Malwarebytes", "Microsoft Edge", "Microsoft Edge WebView2 Runtime",
    "Microsoft OneDrive", "Microsoft Teams", "Microsoft Visual Studio Code",
    "Mozilla Firefox", "Mozilla Thunderbird", "Node.js", "Notepad++", "OpenVPN",
    "OpenVPN Connect", "Oracle VirtualBox", "PowerShell", "PuTTY", "Python",
    "Remote Desktop", "RustDesk", "SQL Server Management Studio", "Tailscale",
    "TeamViewer", "VLC media player", "VMware Tools", "WinRAR", "WinSCP",
    "WireGuard", "Zoom Workplace",
)
_NAMES = set(_PRODUCTS) | {f"Local app {i+1}" for i in range(_MAX_APPS)}
_PRODUCT = re.compile(
    "(" + "|".join(map(re.escape, _PRODUCTS)) + ")"
    r"(?: [0-9]+(?:\.[0-9]+)*)?(?: (?:\((?:x64|x86|32-bit|64-bit)(?: [a-z-]+)?\)|x64|x86))?",
    re.ASCII | re.IGNORECASE,
)
_FIELDS = {"at", "software", "other", "pending", "reboot", "disk", "disk_c", "zone_c", "certs"}


def _integer(value, low, high):
    return type(value) is int and low <= value <= high


def _version(value):
    return type(value) is str and len(value) <= 32 and _VERSION.fullmatch(value)


def validate(value, now):
    """Check the closed wire schema. Null measurements convey no evidence."""
    if value is None:
        return None
    if type(value) is not dict or value.keys() != _FIELDS:
        raise ValueError("Invalid inventory fields")
    if not _integer(value["at"], 1, min(now, _LAST_SECOND)):
        raise ValueError("Invalid inventory time")
    for key, low, high in (("pending", 0, 100000), ("other", 0, 8192),
                           ("disk_c", 1, 150), ("zone_c", 1, 150)):
        if value[key] is not None and not _integer(value[key], low, high):
            raise ValueError("Invalid inventory measurement")
    if value["reboot"] is not None and type(value["reboot"]) is not bool:
        raise ValueError("Invalid reboot indication")
    if value["disk"] not in (None, "healthy", "warning", "unhealthy"):
        raise ValueError("Invalid disk status")
    apps = value["software"]
    if (apps is None) != (value["other"] is None):
        raise ValueError("Incomplete software observation")
    if apps is not None:
        if type(apps) is not dict or len(apps) > len(_NAMES):
            raise ValueError("Invalid inventory list")
        for name, version in apps.items():
            if name not in _NAMES or (version is not None and not _version(version)):
                raise ValueError("Invalid product or version")
    certs = value["certs"]
    if certs is not None and (type(certs) is not list or len(certs) > _MAX_CERTS or
                              any(t is not None and not _integer(t, 1, _LAST_SECOND) for t in certs)):
        raise ValueError("Invalid certificate observations")
    if len(json.dumps(value, separators=(",", ":")).encode("utf-8")) > _LIMIT:
        raise ValueError("Oversized inventory")
    return deepcopy(value)


def _product(name, selections):
    if type(name) is not str or len(name) > 160:
        return None
    if name.casefold() in selections:
        return selections[name.casefold()]
    match = _PRODUCT.fullmatch(name)
    if match:
        return next(p for p in _PRODUCTS if p.lower() == match[1].lower())
    return None


def _software(selections):
    import winreg as reg

    def attribute(key, field):
        try:
            return reg.QueryValueEx(key, field)[0]
        except FileNotFoundError:
            return None

    apps = {}
    other = 0
    uninstall = r"SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall"
    for view in (reg.KEY_WOW64_32KEY, reg.KEY_WOW64_64KEY):
        with reg.OpenKey(reg.HKEY_LOCAL_MACHINE, uninstall, 0, reg.KEY_READ | view) as root:
            count = reg.QueryInfoKey(root)[0]
            if count > 4096:
                return None, None
            for index in range(count):
                with reg.OpenKey(root, reg.EnumKey(root, index), 0, reg.KEY_READ | view) as key:
                    name = attribute(key, "DisplayName")
                    if not name or attribute(key, "SystemComponent") == 1:
                        continue
                    label = _product(name, selections)
                    if label is None:
                        other += 1
                        continue
                    version = attribute(key, "DisplayVersion")
                    # Multiple installed versions cannot identify a single upgrade.
                    if not _version(version) or apps.get(label, version) != version:
                        version = None
                    apps[label] = version
            if count != reg.QueryInfoKey(root)[0]:
                return None, None
    return dict(sorted(apps.items())), other


# Fixed, local Windows PowerShell queries only. No script interpolation, profile,
# shell lookup, download, update installation, certificate validation or export.
_HEALTH = r"""
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
$out = @{ disk=$null; disk_c=$null; zone_c=$null; certs=$null; reboot=$null }
try {
    $out.reboot = (New-Object -ComObject Microsoft.Update.SystemInfo).RebootRequired
} catch {}
try {
    $disks = @(Get-PhysicalDisk -WarningAction SilentlyContinue)
    $worst = 0
    $unknown = $disks.Count -eq 0
    $peak = 0
    foreach ($disk in $disks) {
        $status = $disk.CimInstanceProperties['HealthStatus'].Value
        if ($null -eq $status -or [int]$status -notin 0,1,2) {
            $unknown = $true
        } else {
            $worst = [Math]::Max($worst, [int]$status)
        }
        try {
            $c = [int](Get-StorageReliabilityCounter -PhysicalDisk $disk -WarningAction SilentlyContinue).Temperature
            if ($c -gt $peak -and $c -le 150) { $peak = $c }
        } catch {}
    }
    if ($worst -gt 0 -or !$unknown) { $out.disk = @('healthy','warning','unhealthy')[$worst] }
    if ($peak -gt 0) { $out.disk_c = $peak }
} catch {}
try {
    $zones = Get-CimInstance -Namespace root/wmi -ClassName MSAcpi_ThermalZoneTemperature -Property CurrentTemperature
    foreach ($zone in $zones) {
        $c = [int]([double]$zone.CurrentTemperature / 10 - 273.15)
        if ($c -gt 0 -and $c -le 150 -and $c -gt $out.zone_c) { $out.zone_c = $c }
    }
} catch {}
$selected = [Console]::ReadLine()
if ($selected) {
    try {
        $store = [Security.Cryptography.X509Certificates.X509Store]::new('My','LocalMachine')
        $store.Open('ReadOnly, OpenExistingOnly')
        $expires = @()
        foreach ($id in $selected.Split(',')) {
            $matchesById = $store.Certificates.Find('FindByThumbprint', $id, $false)
            $stamp = $null
            if ($matchesById.Count -eq 1) {
                $stamp = ([DateTimeOffset]$matchesById[0].NotAfter).ToUnixTimeSeconds()
            }
            $expires += ,$stamp
        }
        $out.certs = $expires
    } catch {} finally { if ($store) { $store.Close() } }
}
$out | ConvertTo-Json -Compress
"""

_UPDATES = r"""
$ErrorActionPreference = 'Stop'
$searcher = (New-Object -ComObject Microsoft.Update.Session).CreateUpdateSearcher()
$searcher.Online = $false
$searcher.CanAutomaticallyUpgradeService = $false
$result = $searcher.Search("IsInstalled=0 and IsHidden=0 and Type='Software'")
if ($result.ResultCode -eq 2) { [int]$result.Updates.Count }
"""


def _system_directory():
    buf = ctypes.create_unicode_buffer(32768)
    if not 0 < ctypes.windll.kernel32.GetSystemDirectoryW(buf, len(buf)) < len(buf):
        raise OSError("System directory unavailable")
    return buf.value


def _query(script, selection="", timeout=20):
    try:
        exe = os.path.join(_system_directory(), "WindowsPowerShell", "v1.0", "powershell.exe")
        result = subprocess.run(
            [exe, "-NoLogo", "-NoProfile", "-NonInteractive", "-Command", script],
            input=(selection + "\r\n").encode("ascii"), stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL, check=True, timeout=timeout,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        if len(result.stdout) <= 2048:
            return json.loads(result.stdout)
    except (OSError, ValueError, RecursionError, subprocess.SubprocessError):
        pass
    return None


def _collect(apps, certs):
    at = int(time.time())
    software = other = None
    if apps is not None:
        try:
            software, other = _software(apps)
        except OSError:
            pass
    health = _query(_HEALTH, ",".join(certs or ()))
    if type(health) is not dict:
        health = {}
    expires = health.get("certs")
    if not certs or type(expires) is not list or len(expires) != len(certs):
        expires = None if certs != [] else []
    pending = _query(_UPDATES, timeout=45)
    return validate(dict(at=at, software=software, other=other, pending=pending, certs=expires,
                         **{key: health.get(key) for key in ("disk", "disk_c", "zone_c", "reboot")}), at)


def _settings():
    if os.environ.get("RDPMONITOR_INVENTORY") != "1" or sys.platform != "win32":
        return None
    raw = os.environ.get("RDPMONITOR_INVENTORY_APPS", "")
    labels = [s.strip().casefold() for s in raw.split("|")] if raw else []
    apps = {name: f"Local app {i+1}" for i, name in enumerate(labels)}
    if len(labels) != len(apps) or len(apps) > _MAX_APPS or any(not 1 <= len(s) <= 160 for s in apps):
        apps = None
    raw = os.environ.get("RDPMONITOR_INVENTORY_CERTS", "")
    certs = [s.strip().upper() for s in raw.split(",")] if raw else []
    if (len(certs) > _MAX_CERTS or len(set(certs)) != len(certs)
            or any(not re.fullmatch("[A-F0-9]{40}", s) for s in certs)):
        certs = None
    return apps, certs


_lock = threading.Lock()
_settings_key = None
_cache = None
_due = 0
_running = False


def _refresh(settings):
    global _running, _cache
    result = None
    try:
        result = _collect(*settings)
    except Exception:
        # Never pass platform diagnostics (which can include private data) upstream.
        pass
    finally:
        with _lock:
            if _settings_key == settings:
                _cache = result
            _running = False


def read():
    """Never wait for a registry scan, a sensor or the Windows Update Agent."""
    global _settings_key, _due, _running, _cache
    settings = _settings()
    with _lock:
        if settings != _settings_key:
            _settings_key, _cache, _due = settings, None, 0
        if settings is None:
            return None
        tick = time.monotonic()
        if not _running and tick >= _due:
            _running, _due = True, tick + _REFRESH
            try:
                threading.Thread(target=_refresh, args=(settings,), daemon=True).start()
            except RuntimeError:
                _running = False
        if _cache is not None and 0 <= time.time() - _cache["at"] <= MAX_AGE:
            return deepcopy(_cache)
    return None


def _changes(before, after, event):
    changes = []
    for name in sorted(before.keys() | after.keys()):
        if name not in before:
            changes.append(f"Software detected · {name}")
        elif name not in after:
            changes.append(f"Software no longer detected · {name}")
        elif before[name] and after[name] and before[name] != after[name]:
            changes.append(f"{name} version changed from {before[name]} to {after[name]}")
    for title in changes[:5]:
        event("inventory_software", title)
    if len(changes) > 5:
        event("inventory_software", f"{len(changes)-5} more software changes observed")


def observe(previous, current, now, check, event):
    """Caller owns the transaction and persists the latest validated snapshot."""
    if not current or not 0 <= now - current["at"] <= MAX_AGE:
        return
    if previous and previous["at"] >= current["at"]:
        return
    if previous and previous["software"] is not None and current["software"] is not None:
        _changes(previous["software"], current["software"], event)
    if current["pending"] is not None:
        check("inventory_updates", current["pending"] > 0, "Windows update cache lists pending software")
    if current["reboot"] is not None:
        check("inventory_reboot", current["reboot"], "Windows Update requires a restart")
    if current["disk"] is not None:
        check("inventory_disk", current["disk"] != "healthy", "Windows reports a disk health problem", "critical")
    for field, threshold, label in (("disk_c", 60, "Disk"), ("zone_c", 90, "Thermal zone")):
        if current[field] is not None:
            check("inventory_" + field, current[field] >= threshold, f"{label} temperature at least {threshold} °C")
    certs = current["certs"]
    if certs:
        for kind, window, title, severity in (
            ("inventory_expiry", 30 * 86400, "Selected certificate expires within 30 days or has expired", "warning"),
            ("inventory_expired", 0, "Selected certificate has expired", "critical"),
        ):
            failed = any(t is not None and t <= now + window for t in certs)
            if failed or None not in certs:
                check(kind, failed, title, severity)
