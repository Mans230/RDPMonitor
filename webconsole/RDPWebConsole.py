#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
RDPWebConsole v2 — one-file web control center for any Windows RDP/VPS.

Quick start:   python RDPWebConsole.py            (local: 127.0.0.1, opens browser)
Install local: python RDPWebConsole.py install    (local-only scheduled task)
Remote mode:   python RDPWebConsole.py install-remote
               Requires TLS certificate/key and an explicit source-IP allow-list.
Remove:        python RDPWebConsole.py uninstall

Commands: install | install-remote | uninstall | url | token | rotate-token | (default: run server)
Env: RDPWC_PORT (8399), RDPWC_BIND, RDPWC_TOKEN, RDPWC_RDPDIR (C:\\RDPMonitor)
"""
import os, sys, json, time, socket, threading, subprocess, re
import collections, webbrowser, tempfile, base64, secrets, ssl, hmac, ipaddress, shlex, ctypes, hashlib, contextlib
from sqlite3 import Error as SQLiteError
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs
from http.cookies import SimpleCookie
from action_policy import CONFIRMED_ACTIONS, audit_action, confirmation_arguments, requires_confirmation
from app_icons import get_icon
from app_history import AppHistory, MAX_APPS, MAX_SAMPLE_AGE, app_from_query
from mobile_pairing import Pairings, PairingError, READ_PATHS, MANAGE_PATHS, invitation_handoff
import mobile_files

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(BASE_DIR))
from proxy_security import serve_context, ProxyRejected
from private_panel import validated_url
from audit_store import append_event, read_events, summarize
from bandwidth import adapter_rates, NetworkHistory
# Default to the suite root (parent of this webconsole folder) instead of a
# hard-coded C:\RDPMonitor, so the panel follows wherever the suite is installed.
RDPDIR = os.environ.get("RDPWC_RDPDIR") or os.path.dirname(BASE_DIR)
STATE_FILE = os.path.join(BASE_DIR, "webconsole_state.json")
HIST_FILE = os.path.join(BASE_DIR, "webconsole_history.json")
APP_HISTORY = AppHistory(os.path.join(BASE_DIR, "webconsole_app_history.sqlite3"))
NETWORK_HISTORY = NetworkHistory()
LIVE_RESOURCES = collections.deque(maxlen=301)
AUDIT_FILE = os.path.join(BASE_DIR, "webconsole_audit.jsonl")
USAGE_FILE = os.path.join(BASE_DIR, "usage_audit.jsonl")
PID_FILE = os.path.join(BASE_DIR, "webconsole.pid")
HTML_PATH = os.path.join(BASE_DIR, "webconsole_ui.html")
SHOT_DIR = os.path.join(BASE_DIR, "screenshots")
BACKUP_DIR = os.path.join(RDPDIR, "backup")
BACKUP_CONTROL_DIR = os.path.join(BACKUP_DIR, "control")
BACKUP_REQUEST = os.path.join(BACKUP_CONTROL_DIR, "request.json")
BACKUP_STATUS = os.path.join(BACKUP_CONTROL_DIR, "status.json")
MONITOR_CONTROL_DIR = os.path.join(RDPDIR, "control")
MONITOR_REQUEST = os.path.join(MONITOR_CONTROL_DIR, "request.json")
MONITOR_RESULT = os.path.join(MONITOR_CONTROL_DIR, "result.json")
NO_WINDOW = 0x08000000
IS_WIN = sys.platform == "win32"
TASK_NAME = "RDPWebConsole"
RULE_NAME = "RDPWebConsole"
MAX_BODY = 64 * 1024
MAX_DOWNLOAD = 50 * 1024 * 1024
SESSION_TTL = 30 * 60
MAX_THREADS = 24
MAX_SESSIONS = 64
MAX_AUDIT_SIZE = 2 * 1024 * 1024
SAMPLE_STALE_AFTER = 10
MOBILE_PAIRING_HINT = ("Enable native app pairing by setting mobile_pairing_enabled=true "
                       "(command: python webconsole/RDPWebConsole.py pairing on).")
_sessions = {}
_login_attempts = collections.defaultdict(collections.deque)
_session_lock = threading.Lock()
_login_lock = threading.Lock()
_audit_lock = threading.Lock()
_token_lock = threading.Lock()
_mobile_pairing_lock = threading.Lock()
_otp_lock = threading.Lock()
_used_otps = {}
_panel_request_lock = threading.Lock()
_mobile_pairings = Pairings()
_mobile_files = mobile_files.MobileFiles(RDPDIR)


# ---------------------------------------------------------------- deps
def bootstrap_deps():
    try:
        __import__("psutil")
        return True
    except ImportError:
        print("[setup] psutil is required. Run: python -m pip install -r requirements.txt")
        return False


if not bootstrap_deps():
    print("Cannot continue without psutil. Install manually: pip install psutil")
    if os.name == "nt": os.system("pause")
    sys.exit(1)
import psutil  # noqa: E402


# ---------------------------------------------------------------- utils
def load_json(path, default):
    try:
        with open(path, "r", encoding="utf-8") as f: return json.load(f)
    except Exception: return default

class MinuteHistory:
    """Encode each immutable minute once. Keep the existing JSON array on disk."""
    def __init__(self, rows=()):
        self._rows = collections.deque()
        self._lock = threading.Lock()
        for row in rows if isinstance(rows, (list, tuple)) else ():
            if isinstance(row, dict) and isinstance(row.get("t"), (int, float)):
                self.append(row)

    def append(self, row):
        stamp = row["t"]
        encoded = json.dumps(row, separators=(",", ":")).encode("ascii")
        with self._lock:
            self._rows.append((stamp, encoded))
            while self._rows[0][0] < stamp - 3 * 86400:
                self._rows.popleft()

    def tail(self, count):
        with self._lock:
            rows = list(self._rows)[-count:] if count else []
        return json.loads(b"[" + b",".join(data for _, data in rows) + b"]")

    def write(self, stream):
        with self._lock:
            rows = list(self._rows)
        stream.write("[")
        for i, (_, data) in enumerate(rows):
            if i:
                stream.write(",")
            stream.write(data.decode("ascii"))
        stream.write("]")


def atomic_write(path, data):
    tmp = path + ".tmp." + secrets.token_hex(4)
    try:
        with open(tmp, "w", encoding="utf-8") as f:
            if isinstance(data, MinuteHistory):
                data.write(f)
            else:
                json.dump(data, f, ensure_ascii=False)
        os.replace(tmp, path)
    except Exception:
        try: os.unlink(tmp)
        except Exception: pass
        raise


class _DATA_BLOB(ctypes.Structure):
    _fields_ = [("cbData", ctypes.c_ulong),
                ("pbData", ctypes.POINTER(ctypes.c_char))]


def _blob(data):
    buf = ctypes.create_string_buffer(data, len(data))
    out = _DATA_BLOB(len(data), ctypes.cast(buf, ctypes.POINTER(ctypes.c_char)))
    out._buf = buf
    return out


def dpapi_protect(text, machine=None):
    if not IS_WIN:
        return base64.b64encode(text.encode()).decode()
    inp, out = _blob(text.encode("utf-8")), _DATA_BLOB()
    if machine is None:
        machine = os.path.isfile(os.path.join(RDPDIR, "control", "service.json"))
    if not ctypes.windll.crypt32.CryptProtectData(
            ctypes.byref(inp), None, None, None, None, 4 if machine else 0, ctypes.byref(out)):
        raise OSError("CryptProtectData failed")
    try:
        return base64.b64encode(ctypes.string_at(out.pbData, out.cbData)).decode()
    finally:
        kernel32 = ctypes.windll.kernel32
        kernel32.LocalFree.argtypes = [ctypes.c_void_p]
        kernel32.LocalFree.restype = ctypes.c_void_p
        kernel32.LocalFree(ctypes.cast(out.pbData, ctypes.c_void_p))


def dpapi_unprotect(value):
    raw = base64.b64decode(value)
    if not IS_WIN:
        return raw.decode()
    inp, out = _blob(raw), _DATA_BLOB()
    if not ctypes.windll.crypt32.CryptUnprotectData(
            ctypes.byref(inp), None, None, None, None, 0, ctypes.byref(out)):
        raise OSError("CryptUnprotectData failed")
    try:
        return ctypes.string_at(out.pbData, out.cbData).decode("utf-8")
    finally:
        kernel32 = ctypes.windll.kernel32
        kernel32.LocalFree.argtypes = [ctypes.c_void_p]
        kernel32.LocalFree.restype = ctypes.c_void_p
        kernel32.LocalFree(ctypes.cast(out.pbData, ctypes.c_void_p))


def harden_file(path):
    if not IS_WIN or not os.path.exists(path):
        return True
    rc, _out = run_cmd(["icacls", path, "/inheritance:r", "/grant:r",
                        "*S-1-5-32-544:F", "*S-1-5-18:F"], timeout=20)
    return rc == 0


def harden_private_storage():
    if not IS_WIN:
        return True
    rc, _out = run_cmd(["icacls", BASE_DIR, "/inheritance:r", "/grant:r",
                        "*S-1-5-32-544:(OI)(CI)F", "*S-1-5-18:(OI)(CI)F"], timeout=30)
    return rc == 0

def run_cmd(args, timeout=25):
    try:
        kw = dict(capture_output=True, timeout=timeout)
        if IS_WIN: kw["creationflags"] = NO_WINDOW
        r = subprocess.run(args, **kw)
        out = (r.stdout or b"").decode("utf-8", "replace") + (r.stderr or b"").decode("utf-8", "replace")
        return r.returncode, out
    except Exception as e:
        return -1, repr(e)

def human_b(n):
    if n is None: return None
    n = float(n)
    for u in ("B", "KB", "MB", "GB", "TB"):
        if abs(n) < 1024: return ("%d %s" % (n, u)) if u == "B" else ("%.1f %s" % (n, u))
        n /= 1024
    return "%.1f PB" % n


# ---------------------------------------------------------------- state
def get_state(readonly=False, initialize_only=False):
    st = {} if initialize_only else load_json(STATE_FILE, {})
    changed = False
    legacy_plaintext_token = bool(st.get("token"))
    if st.get("token"):
        if not st.get("token_enc"):
            st["token_enc"] = dpapi_protect(st["token"])
        st.pop("token", None); changed = True
    if legacy_plaintext_token:
        # Old releases exposed a URL token and enabled an administrator shell.
        # A migration must not silently preserve those dangerous defaults.
        st["exec_enabled"] = False
        st["downloads_enabled"] = False
        changed = True
    if not st.get("token_enc"):
        st["token_enc"] = dpapi_protect(secrets.token_urlsafe(32))
        st["created"] = time.time(); changed = True
    for k, v in (("port", 8399), ("bind", "127.0.0.1"),
                 ("exec_enabled", False), ("downloads_enabled", False),
                 ("download_roots", [RDPDIR]), ("tls_cert", ""),
                 ("tls_key", ""), ("allowed_ips", []), ("server_name", ""),
                 ("mobile_pairing_enabled", False)):
        if k not in st: st[k] = v; changed = True
    if changed and not readonly:
        atomic_write(STATE_FILE, st)
    if not readonly and not harden_file(STATE_FILE):
        raise PermissionError("could not protect webconsole_state.json ACL")
    return st

# RDPWC_NO_INIT=1 lets tests and tooling import this module without requiring
# Administrator rights or touching the real state/ACL.
_NO_INIT = os.environ.get("RDPWC_NO_INIT") == "1"

if IS_WIN and not _NO_INIT and not ctypes.windll.shell32.IsUserAnAdmin():
    print("RDPWebConsole must run from an Administrator terminal.")
    sys.exit(1)

STATE = get_state(readonly=_NO_INIT, initialize_only=_NO_INIT)
TOKEN = os.environ.get("RDPWC_TOKEN") or dpapi_unprotect(STATE["token_enc"])
_token_cache = {"mtime": 0.0, "value": TOKEN}


def current_token():
    """Return the live login token, reloading it if the state file changed.

    This lets rotate-token take effect without restarting the server.
    """
    if os.environ.get("RDPWC_TOKEN"):
        return os.environ["RDPWC_TOKEN"]
    with _token_lock:
        try:
            mtime = os.stat(STATE_FILE).st_mtime_ns
        except OSError:
            return _token_cache["value"]
        if mtime != _token_cache["mtime"]:
            st = load_json(STATE_FILE, {}) or {}
            enc = st.get("token_enc")
            try:
                value = dpapi_unprotect(enc) if enc else _token_cache["value"]
            except Exception:
                value = _token_cache["value"]
            if value != _token_cache["value"]:
                with _session_lock:
                    _sessions.clear()
                _token_cache["value"] = value
            _token_cache["mtime"] = mtime
        return _token_cache["value"]
_mobile_pairing_cache = {"mtime": 0.0}


def mobile_pairing_enabled():
    """Return the live pairing toggle, reloading it if the state file changed.

    Mirrors current_token() so `pairing on|off` takes effect without a restart.
    """
    with _mobile_pairing_lock:
        try:
            mtime = os.stat(STATE_FILE).st_mtime_ns
        except OSError:
            return STATE.get("mobile_pairing_enabled") is True
        if mtime != _mobile_pairing_cache["mtime"]:
            st = load_json(STATE_FILE, {}) or {}
            STATE["mobile_pairing_enabled"] = st.get("mobile_pairing_enabled") is True
            _mobile_pairing_cache["mtime"] = mtime
        return STATE.get("mobile_pairing_enabled") is True


try:
    PORT = max(1024, min(65535, int(os.environ.get("RDPWC_PORT", str(STATE.get("port", 8399))))))
except ValueError:
    PORT = 8399
BIND = os.environ.get("RDPWC_BIND", STATE.get("bind", "127.0.0.1"))
EXEC_ENABLED = bool(STATE.get("exec_enabled", False))
DOWNLOADS_ENABLED = bool(STATE.get("downloads_enabled", False))

def audit(action, detail=""):
    rec = {"t": time.time(), "action": action, "detail": str(detail)[:300]}
    with _audit_lock:
        try:
            existed = os.path.exists(AUDIT_FILE)
            if existed and os.path.getsize(AUDIT_FILE) >= MAX_AUDIT_SIZE:
                old = AUDIT_FILE + ".1"
                try: os.remove(old)
                except FileNotFoundError: pass
                os.replace(AUDIT_FILE, old)
                existed = False
            with open(AUDIT_FILE, "a", encoding="utf-8") as f:
                f.write(json.dumps(rec, ensure_ascii=False) + "\n")
            if not existed:
                harden_file(AUDIT_FILE)
        except (OSError, ValueError): pass
    print("[audit] %s %s" % (action, detail))


# ---------------------------------------------------------------- search
SEARCH_LIMIT = 20
SEARCH_MIN_CHARS = 2
SEARCH_MAX_CHARS = 64
SEARCH_PROCESS_DEADLINE = 2.5
SEARCH_FILE_DEADLINE = 2.0
SEARCH_EVENT_SCAN_LINES = 2000


def clean_search_term(raw):
    """One bounded term: whitespace collapsed, at most 64 characters, or empty."""
    if not isinstance(raw, str):
        return ""
    return " ".join(raw.split())[:SEARCH_MAX_CHARS]


def search_rank(text, term):
    """0 exact, 1 prefix, 2 substring, None otherwise. Case-insensitive."""
    value = str(text or "").strip().lower()
    needle = str(term or "").strip().lower()
    if not needle:
        return None
    if value == needle:
        return 0
    if value.startswith(needle):
        return 1
    if needle in value:
        return 2
    return None


def _best_rank(term, *values):
    ranks = [rank for rank in (search_rank(value, term) for value in values) if rank is not None]
    return min(ranks) if ranks else None


def search_process_rows(rows, term, limit=SEARCH_LIMIT):
    """Rank process readings; exact names first, then prefix, then substring, then CPU."""
    found = []
    for row in rows:
        if not isinstance(row, dict):
            continue
        name = str(row.get("name") or "")
        rank = search_rank(name, term)
        if rank is None:
            rank = search_rank(row.get("pid"), term)
        if rank is None:
            continue
        try:
            cpu = float(row.get("cpu") or 0.0)
        except (TypeError, ValueError):
            cpu = 0.0
        found.append((rank, len(name), -cpu, name.lower(), row))
    found.sort(key=lambda item: (item[0], item[1], item[2], item[3]))
    total = len(found)
    return {"items": [dict(item[4]) for item in found[:limit]], "total": total,
            "truncated": total > limit}


def search_app_rows(rows, term, limit=SEARCH_LIMIT):
    found = []
    for row in rows:
        if not isinstance(row, dict):
            continue
        name = str(row.get("app") or "")
        rank = search_rank(name, term)
        if rank is None:
            continue
        try:
            cpu = float(row.get("cpu") or 0.0)
        except (TypeError, ValueError):
            cpu = 0.0
        found.append((rank, len(name), -cpu, name.lower(), row))
    found.sort(key=lambda item: (item[0], item[1], item[2], item[3]))
    total = len(found)
    return {"items": [dict(item[4]) for item in found[:limit]], "total": total,
            "truncated": total > limit}


def search_event_rows(rows, term, limit=SEARCH_LIMIT):
    """Newest-first within a rank so a recent matching event is never buried."""
    found = []
    for row in rows:
        if not isinstance(row, dict):
            continue
        action = str(row.get("action") or "")
        detail = str(row.get("detail") or "")
        actor = str(row.get("actor") or "")
        rank = _best_rank(term, action, detail, actor)
        if rank is None:
            continue
        try:
            at = float(row.get("t") or 0.0)
        except (TypeError, ValueError):
            at = 0.0
        found.append((rank, -at, action.lower(), row))
    found.sort(key=lambda item: (item[0], item[1], item[2]))
    total = len(found)
    return {"items": [dict(item[3]) for item in found[:limit]], "total": total,
            "truncated": total > limit}


def read_audit_tail(limit=SEARCH_EVENT_SCAN_LINES):
    """The newest bounded slice of the activity journal and whether older lines exist.

    A torn final line is ignored. The second value stays true when the journal has
    more lines than the scan window, so a bounded search never reads as complete.
    """
    try:
        with open(AUDIT_FILE, encoding="utf-8") as stream:
            lines = collections.deque(stream, maxlen=limit + 1)
    except OSError:
        return [], False
    older = len(lines) > limit
    records = []
    for line in lines:
        try:
            record = json.loads(line)
            if isinstance(record, dict):
                records.append(record)
        except (ValueError, TypeError):
            continue
    return records[-limit:], older


def search_live_processes(term, limit=SEARCH_LIMIT, deadline=None):
    """Search every running process, not only the top-40 CPU sample.

    The walk is bounded by a deadline and returns truncated=True whenever it
    stopped before visiting every process, so an incomplete result never reads
    as a complete one.
    """
    started = time.monotonic()
    deadline = deadline if deadline is not None else started + SEARCH_PROCESS_DEADLINE
    now = time.time()
    rows = []
    complete = True
    for process in psutil.process_iter(["pid", "name", "memory_info", "cpu_times", "create_time"]):
        if time.monotonic() > deadline:
            complete = False
            break
        try:
            info = process.info
            name = str(info.get("name") or "?")
            rank = _best_rank(term, name, str(process.pid))
            if rank is None:
                continue
            cpu = 0.0
            cpu_times = info.get("cpu_times")
            previous = proc_cpu_prev.get(process.pid)
            if cpu_times is not None and previous and now > previous[1]:
                current = (cpu_times.user or 0) + (cpu_times.system or 0)
                if (info.get("create_time") == previous[2]
                        and now - previous[1] <= MAX_SAMPLE_AGE and current >= previous[0]):
                    cpu = max(0.0, (current - previous[0]) / (now - previous[1]) * 100.0)
            memory = info.get("memory_info")
            rows.append((rank, -cpu, name.lower(), {
                "pid": process.pid, "name": name, "cpu": round(cpu, 1),
                "rss": getattr(memory, "rss", None)}))
        except (psutil.NoSuchProcess, psutil.AccessDenied):
            continue
    rows.sort(key=lambda item: (item[0], item[1], item[2]))
    total = len(rows)
    return {"items": [item[3] for item in rows[:limit]], "total": total,
            "truncated": not complete or total > limit, "complete": complete}


def _can_read_activity(session):
    return (session.get("actor") == "owner"
            and (not session.get("mobile") or session.get("mobile_scope") == "administration"))


def search_activity(term, session, limit=SEARCH_LIMIT):
    if not _can_read_activity(session):
        return {"items": [], "total": 0, "truncated": False, "available": False,
                "error": "Recorded activity needs an administration connection for this server."}
    records, older = read_audit_tail()
    result = search_event_rows(records, term, limit)
    return {**result, "truncated": result["truncated"] or older, "available": True}


def search_transfer_files(term, session, limit=SEARCH_LIMIT):
    try:
        mobile_files.access(session, True)
    except mobile_files.FilesError as exc:
        return {"items": [], "total": 0, "truncated": False, "available": False,
                "error": str(exc)}
    if STATE.get("mobile_files_enabled") is not True or not passkey_mode():
        return {"items": [], "total": 0, "truncated": False, "available": False,
                "error": "File search needs the transfer folder enabled on the server."}
    try:
        return {**_mobile_files.search(term, limit=limit, deadline_seconds=SEARCH_FILE_DEADLINE),
                "available": True}
    except mobile_files.FilesError as exc:
        return {"items": [], "total": 0, "truncated": False, "available": False,
                "error": str(exc)}
    except OSError:
        return {"items": [], "total": 0, "truncated": False, "available": False,
                "error": "The transfer folder could not be read."}


def _search_group(work, unavailable):
    try:
        return work()
    except Exception as exc:
        return {"items": [], "total": 0, "truncated": False, "available": False,
                "error": unavailable % type(exc).__name__}


def search_snapshot(term, session, limit=SEARCH_LIMIT):
    """The one bounded search payload: processes, app groups, transfer files, activity."""
    started = time.monotonic()
    with _lock:
        apps = list(LIVE.get("apps") or ())
    payload = {
        "query": term, "limit": limit,
        "processes": _search_group(lambda: search_live_processes(term, limit),
                                   "Process search failed (%s)."),
        "apps": _search_group(lambda: search_app_rows(apps, term, limit),
                              "Application search failed (%s)."),
        "files": _search_group(lambda: search_transfer_files(term, session, limit),
                               "File search failed (%s)."),
        "events": _search_group(lambda: search_activity(term, session, limit),
                                "Activity search failed (%s)."),
    }
    payload["elapsed_ms"] = round((time.monotonic() - started) * 1000, 1)
    return payload


# ---------------------------------------------------------------- RDPMonitor integration
def rdpm_config(): return load_json(os.path.join(RDPDIR, "config.json"), {}) or {}
def rdpm_blocked(): return load_json(os.path.join(RDPDIR, "blocked.json"), {}) or {}
def rdpm_traffic(): return load_json(os.path.join(RDPDIR, "traffic.json"), {}) or {}
def rdpm_history(): return load_json(os.path.join(RDPDIR, "history.json"), []) or []


# Alert thresholds live in RDPMonitor's own config.json; this projection only
# reads them. Nothing here writes config or imports rdp_monitor (import-time
# side effects prohibited): a missing or malformed required threshold fails
# closed and the endpoint answers 503.
_POLICY_KEYS = (
    ("cpu", "cpu_alert_threshold", 100.0),
    ("ram", "ram_alert_threshold", 100.0),
    ("danger", "danger_threshold", 100.0),
    ("critical", "critical_threshold", 100.0),
    ("disk", "disk_threshold", 99.0),
)


def _finite_number(value):
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    value = float(value)
    if value != value or value in (float("inf"), float("-inf")):
        return None
    return value


def _policy_number(cfg, config_key, upper):
    """Required threshold: a finite number within the monitor's sane range."""
    value = _finite_number(cfg.get(config_key))
    if value is None or not 0.0 < value <= upper:
        raise ValueError("policy %s missing or malformed" % config_key)
    return value


def alert_status_projection(snapshot):
    """Project only app-readable policy and measurements. Invalid policy raises ValueError."""
    cfg = rdpm_config()
    if not isinstance(cfg, dict):
        raise ValueError("invalid alert policy")
    policy = {name: _policy_number(cfg, key, upper) for name, key, upper in _POLICY_KEYS}
    now = time.time()
    ts = _finite_number(snapshot.get("ts"))
    ts = int(ts) if ts and ts > 0 else 0

    def usage(key):
        reading = snapshot.get(key)
        return _finite_number(reading.get("pct")) if isinstance(reading, dict) else None

    cpu, ram = usage("cpu"), usage("ram")
    disks = {}
    entries = snapshot.get("disks")
    for d in entries if isinstance(entries, (tuple, list)) else ():
        if not isinstance(d, dict) or not d.get("mount"):
            continue
        pct = _finite_number(d.get("pct"))
        if pct is not None:
            disks[str(d["mount"])] = pct
    # The monitor accepts numeric strings for this Unix timestamp.
    muted_until = float(cfg.get("muted_until", 0) or 0)
    if _finite_number(muted_until) is None:
        raise ValueError("invalid mute deadline")
    return {"version": 1, "now": int(now), "ts": ts,
            "cpu": cpu, "ram": ram, "disks": disks, "policy": policy,
            "muted": bool(muted_until > now)}


@contextlib.contextmanager
def blocked_file_guard():
    """Cross-process mutex shared with the patched RDPMonitor core."""
    handle = None
    acquired = False
    try:
        if IS_WIN:
            name = "Global\\RDPMonitorBlocked_" + hashlib.sha256(
                os.path.abspath(RDPDIR).lower().encode()).hexdigest()[:20]
            k = ctypes.windll.kernel32
            k.CreateMutexW.restype = ctypes.c_void_p
            k.CreateMutexW.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_wchar_p]
            k.WaitForSingleObject.argtypes = [ctypes.c_void_p, ctypes.c_ulong]
            k.WaitForSingleObject.restype = ctypes.c_ulong
            k.ReleaseMutex.argtypes = [ctypes.c_void_p]
            k.CloseHandle.argtypes = [ctypes.c_void_p]
            handle = k.CreateMutexW(None, False, name)
            if not handle:
                raise TimeoutError("blocked.json lock creation failed")
            wait = k.WaitForSingleObject(handle, 15000)
            # WAIT_OBJECT_0 (0) and WAIT_ABANDONED (0x80) both mean we own the
            # mutex now; a previous holder that crashed must not lock us out.
            if wait not in (0, 0x80):
                raise TimeoutError("blocked.json lock timeout")
            acquired = True
        yield
    finally:
        if handle:
            if acquired:
                ctypes.windll.kernel32.ReleaseMutex(handle)
            ctypes.windll.kernel32.CloseHandle(handle)


def valid_ip(value):
    try:
        return str(ipaddress.ip_address(str(value).strip()))
    except ValueError:
        return None

def block_ip(ip):
    return panel_request("block_ip", {"ip": str(ip)}, timeout=90)

def unblock_ip(ip):
    return panel_request("unblock_ip", {"ip": str(ip)}, timeout=90)

def rdp_sessions():
    rc, out = run_cmd(["qwinsta"]) if IS_WIN else (1, "")
    sessions = []
    if rc == 0 and out:
        states = {"active", "disc", "listen", "conn", "idle", "down"}
        for line in out.splitlines():
            toks = line.split()
            idx = None
            for i, t in enumerate(toks):
                if t.lower().rstrip("#") in states: idx = i; break
            if idx is None or idx < 2: continue
            user = toks[idx - 2]
            if not user or user.lower().startswith(("rdp-tcp", "console", "service", ">")): continue
            sessions.append({"session": toks[0].lstrip(">"), "user": user,
                             "id": toks[idx - 1], "state": toks[idx]})
    if not sessions:
        for u in psutil.users():
            term = u.terminal or "console"
            sessions.append({"session": term, "user": u.name, "id": "",
                             "state": "RDP" if "rdp" in term.lower() else "active"})
    return sessions

def get_rdp_ips():
    port = str(rdpm_config().get("rdp_port", 3389)); ips = set()
    try:
        for c in psutil.net_connections(kind="tcp"):
            if c.status == psutil.CONN_ESTABLISHED and c.laddr and str(c.laddr.port) == port and c.raddr:
                ips.add(c.raddr.ip)
    except Exception: pass
    return sorted(ips)


# ---------------------------------------------------------------- disk monitoring
DISK_CACHE_SECONDS = 10.0
DISK_USAGE_MAX_ENTRIES = 40000
DISK_USAGE_MAX_DEPTH = 4
DISK_USAGE_DEADLINE_SECONDS = 3.0
DISK_USAGE_CHILDREN = 60
DISK_USAGE_CACHE_ENTRIES = 16
DISK_PROCESS_SCAN_LIMIT = 300
DISK_PROCESS_ROWS = 120
_disk_usage_cache = {}
_disk_usage_cache_lock = threading.Lock()
_disk_usage_scan_lock = threading.Lock()
_disk_process_cache = {"at": 0.0, "payload": None}
_disk_process_lock = threading.Lock()
_disk_policy_cache = {"at": 0.0, "value": None}
_disk_policy_lock = threading.Lock()


class DiskUsageError(ValueError):
    """A folder request that cannot be served (outside the volumes, missing, malformed)."""


def _counter_delta(cur, prev, key):
    """A non-negative counter delta, or None when the counter is missing or moved backwards."""
    a, b = cur.get(key), prev.get(key)
    if isinstance(a, bool) or isinstance(b, bool): return None
    if not isinstance(a, (int, float)) or not isinstance(b, (int, float)): return None
    delta = float(a) - float(b)
    if delta != delta or delta < 0 or delta == float("inf"): return None
    return delta


def disk_rate_row(cur, prev, seconds):
    """Measured per-device rates from two counter readings, or None when bytes are unusable.

    IOPS stay None when a platform omits operation counts and latency stays None when it omits
    service times. Callers must present those as unavailable instead of a measured zero.
    """
    if not isinstance(seconds, (int, float)) or seconds <= 0: return None
    read_bytes = _counter_delta(cur, prev, "read_bytes")
    write_bytes = _counter_delta(cur, prev, "write_bytes")
    if read_bytes is None or write_bytes is None: return None
    row = {"read_bps": round(read_bytes / seconds, 1), "write_bps": round(write_bytes / seconds, 1),
           "read_iops": None, "write_iops": None, "latency_ms": None}
    read_ops = _counter_delta(cur, prev, "read_count")
    write_ops = _counter_delta(cur, prev, "write_count")
    if read_ops is not None and write_ops is not None:
        row["read_iops"] = round(read_ops / seconds, 2)
        row["write_iops"] = round(write_ops / seconds, 2)
        read_ms = _counter_delta(cur, prev, "read_time")
        write_ms = _counter_delta(cur, prev, "write_time")
        operations = read_ops + write_ops
        if operations > 0 and read_ms is not None and write_ms is not None:
            row["latency_ms"] = round((read_ms + write_ms) / operations, 3)
    return row


def disk_threshold_policy():
    """The monitor's disk alert threshold, re-read at most once per cache window.

    RDPMonitor clamps disk_threshold to 10..99. A missing or malformed value falls back to the
    documented monitor default (90) and is labelled, never silently treated as healthy.
    """
    now = time.monotonic()
    with _disk_policy_lock:
        cached = _disk_policy_cache["value"]
        if cached is not None and now - _disk_policy_cache["at"] < DISK_CACHE_SECONDS:
            return dict(cached)
    cfg = rdpm_config()
    value = _finite_number(cfg.get("disk_threshold")) if isinstance(cfg, dict) else None
    payload = ({"threshold_pct": value, "source": "configured"} if value is not None and 10 <= value <= 99
               else {"threshold_pct": 90.0, "source": "monitor-default"})
    with _disk_policy_lock:
        _disk_policy_cache.update(at=now, value=payload)
    return dict(payload)


def _disk_mounts():
    with _lock:
        disks = [dict(d) for d in (LIVE.get("disks") or []) if isinstance(d, dict)]
    if not disks:
        try:
            disks = [{"mount": p.mountpoint, "device": p.device, "fstype": p.fstype}
                     for p in psutil.disk_partitions(all=False)]
        except Exception:
            disks = []
    roots = []
    for disk in disks:
        root = disk.get("mount") or disk.get("device")
        if isinstance(root, str) and root: roots.append(root)
    return roots


def _normal_path(path):
    return os.path.normcase(os.path.realpath(os.path.abspath(path)))


def _inside_volumes(path, roots):
    target = _normal_path(path)
    for root in roots:
        base = _normal_path(root)
        if target == base or target.startswith(base.rstrip("\\/") + os.sep):
            return True
    return False


def _linked_directory(entry):
    """True for a symlink or junction: listed for honesty, never traversed (no loops or escapes)."""
    try:
        if entry.is_symlink(): return True
        is_junction = getattr(entry, "is_junction", None)
        return bool(is_junction is not None and is_junction())
    except OSError:
        return True


class _DiskBudget:
    """One shared entry/deadline budget for a whole folder scan."""

    def __init__(self, max_entries, deadline_seconds):
        self.max_entries = max_entries
        self.deadline = time.monotonic() + deadline_seconds
        self.remaining = max_entries
        self.scanned = 0
        self.truncated = False
        self.depth_limited = False

    def spend(self):
        if self.remaining <= 0 or time.monotonic() > self.deadline:
            self.truncated = True
            return False
        self.remaining -= 1
        self.scanned += 1
        return True


def _scan_folder(path, budget, depth):
    """(size_bytes, complete, denied_entries) for a directory, bounded by the shared budget."""
    if depth > DISK_USAGE_MAX_DEPTH:
        budget.depth_limited = True
        return 0, False, 0
    size, complete, denied = 0, True, 0
    try:
        iterator = os.scandir(path)
    except OSError:
        return 0, False, 1
    try:
        with iterator:
            for entry in iterator:
                if not budget.spend():
                    complete = False
                    break
                try:
                    if entry.is_dir(follow_symlinks=False):
                        if _linked_directory(entry): continue
                        child_size, child_complete, child_denied = _scan_folder(entry.path, budget, depth + 1)
                        size += child_size
                        denied += child_denied
                        if not child_complete: complete = False
                    elif entry.is_file(follow_symlinks=False):
                        size += entry.stat(follow_symlinks=False).st_size
                except OSError:
                    denied += 1
                    complete = False
    except OSError:
        denied += 1
        complete = False
    return size, complete and denied == 0, denied


def _scan_usage(path, started):
    budget = _DiskBudget(DISK_USAGE_MAX_ENTRIES, DISK_USAGE_DEADLINE_SECONDS)
    limits = {"max_entries": DISK_USAGE_MAX_ENTRIES, "max_depth": DISK_USAGE_MAX_DEPTH,
              "deadline_seconds": DISK_USAGE_DEADLINE_SECONDS}
    try:
        iterator = os.scandir(path)
    except OSError:
        return {"path": path, "name": os.path.basename(path.rstrip("\\/")) or path,
                "ts": time.time(), "readable": False, "total_bytes": None, "complete": False,
                "truncated": False, "depth_limited": False, "denied": 1, "scanned_entries": 0,
                "elapsed_ms": round((time.monotonic() - started) * 1000),
                "limits": limits, "cache_seconds": DISK_CACHE_SECONDS,
                "children": [], "children_total": 0, "children_truncated": 0}
    children, total, denied_total, complete = [], 0, 0, True
    with iterator:
        for entry in iterator:
            if not budget.spend():
                complete = False
                break
            try:
                if entry.is_dir(follow_symlinks=False):
                    if _linked_directory(entry):
                        children.append({"path": entry.path, "name": entry.name, "kind": "dir",
                                         "size_bytes": None, "complete": False, "denied": 0, "linked": True})
                        complete = False
                        continue
                    size, child_complete, denied = _scan_folder(entry.path, budget, 1)
                    total += size
                    denied_total += denied
                    if not child_complete: complete = False
                    children.append({"path": entry.path, "name": entry.name, "kind": "dir",
                                     "size_bytes": size, "complete": child_complete, "denied": denied,
                                     "linked": False})
                elif entry.is_file(follow_symlinks=False):
                    size = entry.stat(follow_symlinks=False).st_size
                    total += size
                    children.append({"path": entry.path, "name": entry.name, "kind": "file",
                                     "size_bytes": size, "complete": True, "denied": 0, "linked": False})
                else:
                    children.append({"path": entry.path, "name": entry.name, "kind": "other",
                                     "size_bytes": None, "complete": False, "denied": 0, "linked": False})
                    complete = False
            except OSError:
                denied_total += 1
                complete = False
                children.append({"path": entry.path, "name": entry.name, "kind": "other",
                                 "size_bytes": None, "complete": False, "denied": 1, "linked": False})
    children.sort(key=lambda row: (row["size_bytes"] is None, -(row["size_bytes"] or 0), row["name"].lower()))
    dropped = max(0, len(children) - DISK_USAGE_CHILDREN)
    return {"path": path, "name": os.path.basename(path.rstrip("\\/")) or path,
            "ts": time.time(), "readable": True, "total_bytes": total,
            "complete": complete and not budget.truncated and not budget.depth_limited,
            "truncated": budget.truncated, "depth_limited": budget.depth_limited,
            "denied": denied_total, "scanned_entries": budget.scanned,
            "elapsed_ms": round((time.monotonic() - started) * 1000),
            "limits": limits, "cache_seconds": DISK_CACHE_SECONDS,
            "children": children[:DISK_USAGE_CHILDREN],
            "children_total": len(children), "children_truncated": dropped}


def disk_usage_report(path):
    """Bounded one-folder report with recursive sizes for its immediate children.

    The scan never follows links/junctions, never leaves the monitored volumes, and stops at the
    entry, depth and deadline limits. Incomplete sizes are labelled instead of presented as exact.
    """
    if not isinstance(path, str) or not path.strip() or "\x00" in path:
        raise DiskUsageError("Choose a folder to inspect.")
    if not os.path.isabs(path):
        raise DiskUsageError("The folder path must be absolute.")
    path = os.path.realpath(os.path.abspath(path))
    roots = _disk_mounts()
    if not roots:
        raise DiskUsageError("No disk volumes are currently reported by the server.")
    if not _inside_volumes(path, roots):
        raise DiskUsageError("That folder is outside the monitored disk volumes.")
    if not os.path.isdir(path):
        raise DiskUsageError("That folder does not exist on this server.")
    key = _normal_path(path)
    with _disk_usage_cache_lock:
        cached = _disk_usage_cache.get(key)
        if cached and time.monotonic() - cached[0] <= DISK_CACHE_SECONDS:
            return cached[1]
    with _disk_usage_scan_lock:
        with _disk_usage_cache_lock:
            cached = _disk_usage_cache.get(key)
            if cached and time.monotonic() - cached[0] <= DISK_CACHE_SECONDS:
                return cached[1]
        payload = _scan_usage(path, time.monotonic())
        with _disk_usage_cache_lock:
            _disk_usage_cache[key] = (time.monotonic(), payload)
            if len(_disk_usage_cache) > DISK_USAGE_CACHE_ENTRIES:
                oldest = sorted(_disk_usage_cache, key=lambda item: _disk_usage_cache[item][0])
                for stale in oldest[:len(_disk_usage_cache) - DISK_USAGE_CACHE_ENTRIES]:
                    _disk_usage_cache.pop(stale, None)
        return payload


def disk_process_working_dirs():
    """Working directories psutil can report for up to 300 processes, briefly cached.

    A cwd the platform or permissions do not expose is returned as null with a status; it is
    never guessed from the executable path or the process name.
    """
    with _disk_process_lock:
        cached = _disk_process_cache["payload"]
        if cached is not None and time.monotonic() - _disk_process_cache["at"] <= DISK_CACHE_SECONDS:
            return cached
    try:
        processes = list(psutil.process_iter(["pid", "name", "username", "memory_info"]))
    except Exception as exc:
        raise RuntimeError("Process working directories are unavailable.") from exc
    candidates = []
    for process in processes:
        try:
            info = process.info
            pid = info.get("pid")
            if not isinstance(pid, int) or pid <= 0: continue
            candidates.append((getattr(info.get("memory_info"), "rss", None) or 0, pid, process, info))
        except (psutil.NoSuchProcess, psutil.AccessDenied):
            continue
    candidates.sort(key=lambda row: -row[0])
    rows, denied, unknown = [], 0, 0
    for _memory, pid, process, info in candidates[:DISK_PROCESS_SCAN_LIMIT]:
        cwd, status = None, "ok"
        try:
            cwd = process.cwd()
        except psutil.AccessDenied:
            status = "denied"
        except (psutil.NoSuchProcess, psutil.ZombieProcess):
            status = "unknown"
        except Exception:
            status = "unknown"
        if not isinstance(cwd, str) or not cwd:
            cwd = None
            if status == "ok": status = "unknown"
        if status == "denied": denied += 1
        elif status == "unknown": unknown += 1
        rows.append({"pid": pid, "name": str(info.get("name") or "Unavailable"),
                     "user": str(info.get("username") or ""), "cwd": cwd, "cwd_status": status})
    truncated = len(candidates) > DISK_PROCESS_SCAN_LIMIT or len(rows) > DISK_PROCESS_ROWS
    status = "partial" if (denied or unknown or truncated) else "ok"
    payload = {"ts": time.time(), "status": status, "scanned": len(candidates),
               "attempted": len(rows), "returned": min(len(rows), DISK_PROCESS_ROWS),
               "scan_limit": DISK_PROCESS_SCAN_LIMIT, "denied": denied, "unknown": unknown,
               "truncated": truncated, "cache_seconds": DISK_CACHE_SECONDS, "items": rows[:DISK_PROCESS_ROWS]}
    with _disk_process_lock:
        _disk_process_cache.update(at=time.monotonic(), payload=payload)
    return payload


# ---------------------------------------------------------------- live sampler
_lock = threading.Lock()
LIVE = {}
HIST = MinuteHistory([] if _NO_INIT else load_json(HIST_FILE, []))
_last_stats_read = float("-inf")


def _rdp_sample(key, reader, interval):
    now = time.monotonic()
    cached = _prev.get(key)
    if cached is None or now - cached[0] >= interval:
        cached = (now, reader())
        _prev[key] = cached
    return cached[1]

_prev = {"t": None, "net_t": None, "net": {}, "disk": {}, "cpu_times": None}
proc_cpu_prev = {}
LAST_ERR = None

def sample_once():
    global LAST_ERR
    now = time.time(); prev_t = _prev["t"]
    try:
        cpu_pct = psutil.cpu_percent(interval=None)
        per_core = psutil.cpu_percent(interval=None, percpu=True)
        freq = psutil.cpu_freq()
        ct = psutil.cpu_times()
        steal = None
        if prev_t and _prev["cpu_times"] is not None and now > prev_t:
            dt = now - prev_t
            cap = dt * (psutil.cpu_count() or 1)
            acc = sum(v for v in ct._asdict().values()) - sum(v for v in _prev["cpu_times"]._asdict().values())
            steal = max(0.0, (cap - acc) / cap * 100.0)
        _prev["t"] = now; _prev["cpu_times"] = ct
        vm = psutil.virtual_memory(); sm = psutil.swap_memory()

        disks = []
        for p in psutil.disk_partitions(all=False):
            try: u = psutil.disk_usage(p.mountpoint)
            except Exception: continue
            disks.append({"dev": p.device, "mount": p.mountpoint, "fstype": p.fstype,
                          "total": u.total, "used": u.used, "free": u.free, "pct": u.percent})
        dmap, disk_error = {}, None
        try:
            for name, c in (psutil.disk_io_counters(perdisk=True) or {}).items(): dmap[name] = c._asdict()
        except Exception as exc:
            disk_error = type(exc).__name__

        nics, nmap, network_error = [], {}, None
        network_wall_time, network_monotonic_time = time.time(), time.monotonic()
        try:
            counters = psutil.net_io_counters(pernic=True, nowrap=False) or {}
            network_wall_time, network_monotonic_time = time.time(), time.monotonic()
            addrs = psutil.net_if_addrs() or {}
            stats = psutil.net_if_stats() or {}
            for name, c in counters.items():
                nmap[name] = c._asdict(); ips = []
                for a in addrs.get(name, []):
                    if int(a.family) in (socket.AF_INET, socket.AF_INET6): ips.append(a.address)
                st = stats.get(name)
                nics.append({"name": name, "sent": c.bytes_sent, "recv": c.bytes_recv,
                             "errin": c.errin, "errout": c.errout, "dropin": c.dropin,
                             "dropout": c.dropout, "packets_sent": c.packets_sent,
                             "packets_recv": c.packets_recv, "up": bool(st.isup) if st else None,
                             "speed": getattr(st, "speed", None) if st else None, "ips": ips})
        except Exception as exc:
            network_error = "Network counters unavailable: " + type(exc).__name__

        apps = collections.defaultdict(lambda: {"cpu": 0.0, "ram": 0, "io_r": 0, "io_w": 0, "procs": 0, "pids": []})
        incomplete_apps = set()
        procs_rows = []
        for p in psutil.process_iter(["pid", "name", "username", "memory_info", "cpu_times",
                                      "io_counters", "create_time", "status"]):
            try:
                info = p.info; name = info.get("name") or "?"
                group = name.lower()
                cpu_t = info.get("cpu_times"); mi = info.get("memory_info"); ioc = info.get("io_counters")
                cpu_now = 0.0
                cpu_measured = False
                if cpu_t:
                    cur = (cpu_t.user or 0) + (cpu_t.system or 0)
                    prevt = proc_cpu_prev.get(p.pid)
                    created = info.get("create_time")
                    if prevt and now > prevt[1]:
                        cpu_now = max(0.0, (cur - prevt[0]) / (now - prevt[1]) * 100.0)
                        cpu_measured = (created is not None and created == prevt[2]
                                        and now - prevt[1] <= MAX_SAMPLE_AGE and cur >= prevt[0])
                    proc_cpu_prev[p.pid] = (cur, now, created)
                working_set = getattr(mi, "rss", None)
                if not cpu_measured or working_set is None:
                    incomplete_apps.add(group)
                rss = working_set or 0
                ior = getattr(ioc, "read_bytes", 0) if ioc is not None else 0
                iow = getattr(ioc, "write_bytes", 0) if ioc is not None else 0
                a = apps[group]
                a["cpu"] += cpu_now; a["ram"] += rss; a["io_r"] += ior; a["io_w"] += iow; a["procs"] += 1
                if len(a["pids"]) < 60: a["pids"].append(p.pid)
                if len(procs_rows) < 400:
                    procs_rows.append({"pid": p.pid, "name": name, "user": info.get("username") or "",
                                       "cpu": round(cpu_now, 1), "rss": rss, "status": info.get("status") or ""})
            except (psutil.NoSuchProcess, psutil.AccessDenied):
                continue
        if len(proc_cpu_prev) > 1200:
            alive = set(x.pid for x in psutil.process_iter(["pid"]))
            for pid in list(proc_cpu_prev):
                if pid not in alive: del proc_cpu_prev[pid]
        prev_apps = LIVE.get("apps") or []
        prev_by = {a["app"]: a for a in prev_apps}
        dt = now - LIVE.get("ts", now - 2) if LIVE.get("ts") else 2.0
        app_list = []
        for name, a in apps.items():
            pa = prev_by.get(name); io_rps = io_wps = 0.0
            if pa and dt > 0:
                io_rps = max(0.0, (a["io_r"] - pa.get("io_r_total", 0)) / dt)
                io_wps = max(0.0, (a["io_w"] - pa.get("io_w_total", 0)) / dt)
            app_list.append({"app": name, "cpu": round(a["cpu"], 1), "ram": a["ram"], "procs": a["procs"],
                             "io_rps": round(io_rps, 1), "io_wps": round(io_wps, 1),
                             "io_r_total": a["io_r"], "io_w_total": a["io_w"], "pids": a["pids"]})
        app_list.sort(key=lambda x: -(x["cpu"] + x["ram"] / 1048576))

        net_rate, disk_rate, disk_io = {}, {}, {
            "status": "warming_up", "read_bps": None, "write_bps": None,
            "read_iops": None, "write_iops": None, "latency_ms": None,
            "devices": [], "detail": None}
        dt = now - prev_t if prev_t else 0
        if network_error is None:
            net_dt = now - _prev["net_t"] if _prev.get("net_t") is not None else 0
            net_rate = adapter_rates(_prev["net"], nmap, net_dt)
            _prev["net"], _prev["net_t"] = nmap, now
        skipped_devices = []
        for name, cur in dmap.items():
            pv = _prev["disk"].get(name)
            if not pv or dt <= 0: continue
            row = disk_rate_row(cur, pv, dt)
            if row is None:
                skipped_devices.append(name)
                continue
            disk_rate[name] = {"r": row["read_bps"], "w": row["write_bps"]}
            disk_io["devices"].append(dict(device=name, **row))
        _prev["disk"] = dmap
        if disk_error is not None:
            disk_io.update(status="unavailable", detail="Disk I/O counters are unavailable (%s)." % disk_error)
        elif not dmap:
            disk_io.update(status="unavailable", detail="No disk performance counters were reported.")
        elif disk_io["devices"]:
            disk_io["status"] = "measured"
            for key in ("read_bps", "write_bps", "read_iops", "write_iops"):
                values = [row[key] for row in disk_io["devices"] if row.get(key) is not None]
                disk_io[key] = round(sum(values), 1) if values else None
            timed = [row for row in disk_io["devices"]
                     if row.get("latency_ms") is not None and (row.get("read_iops") or row.get("write_iops"))]
            if timed:
                weight = sum((row.get("read_iops") or 0) + (row.get("write_iops") or 0) for row in timed)
                disk_io["latency_ms"] = round(sum(row["latency_ms"] * ((row.get("read_iops") or 0) +
                    (row.get("write_iops") or 0)) for row in timed) / weight, 3)
            if skipped_devices:
                disk_io["detail"] = ("Counters reset or moved backwards for %s; rates were skipped for this sample."
                                     % ", ".join(sorted(skipped_devices)[:4]))
        else:
            reset = bool(skipped_devices) and prev_t is not None
            disk_io.update(status="counter_reset" if reset else "warming_up",
                           detail=("Disk counters reset; measuring again." if reset
                                   else "Waiting for a second disk counter reading."))
        snap = {"ts": now, "hostname": socket.gethostname(),
                "cpu": {"pct": cpu_pct, "per_core": per_core, "cores": psutil.cpu_count(),
                        "physical": psutil.cpu_count(logical=False), "freq": getattr(freq, "current", None),
                        "freq_max": getattr(freq, "max", None),
                        "steal": round(steal, 1) if steal is not None else None,
                        "ctx": psutil.cpu_stats().ctx_switches, "irq": psutil.cpu_stats().interrupts},
                "ram": {"total": vm.total, "used": vm.used, "avail": vm.available, "pct": vm.percent,
                        "swap_total": sm.total, "swap_used": sm.used, "swap_pct": sm.percent},
                "disks": disks, "disk_rate": disk_rate, "disk_io": disk_io, "nic_rate": net_rate,
                "up_bps": sum(v["up"] for v in net_rate.values() if v["up"] is not None) if any(v["up"] is not None for v in net_rate.values()) else None,
                "down_bps": sum(v["down"] for v in net_rate.values() if v["down"] is not None) if any(v["down"] is not None for v in net_rate.values()) else None,
                "network_error": network_error,
                "disk_r_bps": sum(v["r"] for v in disk_rate.values()),
                "disk_w_bps": sum(v["w"] for v in disk_rate.values()),
                "nics": nics, "apps": app_list[:MAX_APPS],
                "procs": sorted(procs_rows, key=lambda x: -x["cpu"])[:40],
                "proc_count": sum(a["procs"] for a in apps.values()),
                "sessions": _rdp_sample("sessions", rdp_sessions, 10),
                "rdp_ips": _rdp_sample("rdp_ips", get_rdp_ips, 30)}
        with _lock:
            if LIVE_RESOURCES and now <= LIVE_RESOURCES[-1]["t"]:
                LIVE_RESOURCES.clear()
            resource_point = {"t": now, "c": snap["cpu"]["pct"], "r": snap["ram"]["pct"]}
            if disk_io["status"] == "measured":
                for key, name in (("read_bps", "dr"), ("write_bps", "dw"),
                                  ("read_iops", "ir"), ("write_iops", "iw")):
                    if disk_io[key] is not None: resource_point[name] = disk_io[key]
            LIVE_RESOURCES.append(resource_point)
            while LIVE_RESOURCES and LIVE_RESOURCES[0]["t"] < now - 300:
                LIVE_RESOURCES.popleft()
            LIVE.clear(); LIVE.update(snap)
    except Exception as e:
        LAST_ERR = repr(e)
        return

    if prev_t is not None and 0 < now - prev_t <= MAX_SAMPLE_AGE:
        measured_apps = [app for app in snap["apps"] if app["app"] not in incomplete_apps]
        try:
            APP_HISTORY.record(measured_apps, snap["cpu"]["cores"], sampled_at=now)
        except (OSError, SQLiteError):
            pass


def network_sample_once():
    try:
        wall = time.time()
        mono = time.monotonic()
        counters = psutil.net_io_counters(pernic=True, nowrap=False) or {}
        NETWORK_HISTORY.observe(counters, sampled_at=wall, monotonic_at=mono)
    except Exception:
        NETWORK_HISTORY.observe(None)


def network_snapshot(*, since=None):
    snap = NETWORK_HISTORY.snapshot(since=since)
    try:
        stats = psutil.net_if_stats() or {}
        for row in snap.get("adapters", ()):
            nic = stats.get(row.get("name"))
            row["link_up"] = bool(nic.isup) if nic is not None else None
            row["speed"] = getattr(nic, "speed", None) if nic is not None else None
    except Exception:
        pass
    return snap


def per_minute_job():
    while True:
        time.sleep(60)
        try:
            with _lock: s = dict(LIVE)
            if not s: continue
            HIST.append({"t": time.time(), "c": s["cpu"]["pct"], "r": s["ram"]["pct"],
                         "steal": s["cpu"].get("steal"), "up": s["up_bps"], "down": s["down_bps"],
                         "dr": s["disk_r_bps"], "dw": s["disk_w_bps"], "nics": s.get("nic_rate", {})})
            atomic_write(HIST_FILE, HIST)
        except Exception: pass


# ---------------------------------------------------------------- actions
def act_kill(pids):
    n, errs = 0, []
    for pid in list(pids)[:50]:
        try:
            pid = int(pid)
            if pid in (0, 4, os.getpid()):
                raise ValueError("protected PID")
            p = psutil.Process(pid); nm = p.name(); p.kill(); n += 1
            audit("kill", "%s pid=%s" % (nm, pid))
        except Exception as e: errs.append("%s:%s" % (pid, e))
    return n, errs

def act_proc_detail(pid):
    p = psutil.Process(int(pid))
    d = p.as_dict(attrs=["pid", "name", "exe", "cmdline", "username", "status", "create_time",
                         "cpu_percent", "memory_info", "io_counters", "num_threads"])
    try:
        conns_raw = p.net_connections()[:15]
    except Exception:
        conns_raw = []
    conns = [{"l": "%s:%s" % (c.laddr.ip, c.laddr.port) if c.laddr else "",
              "r": "%s:%s" % (c.raddr.ip, c.raddr.port) if c.raddr else "",
              "s": c.status} for c in conns_raw]
    mi, ioc = d.get("memory_info"), d.get("io_counters")
    audit("proc_detail", "%s" % pid)
    return {"pid": d.get("pid"), "name": d.get("name"), "exe": d.get("exe"),
            "cmdline": " ".join(d.get("cmdline") or [])[:500], "user": d.get("username"),
            "status": str(d.get("status")), "started": d.get("create_time"),
            "cpu": d.get("cpu_percent"), "rss": getattr(mi, "rss", None),
            "vms": getattr(mi, "vms", None), "threads": d.get("num_threads"),
            "io_read": getattr(ioc, "read_bytes", None), "io_write": getattr(ioc, "write_bytes", None),
            "conns": conns}

def act_clean_temp():
    freed, files = 0, 0
    for d in (tempfile.gettempdir(), r"C:\Windows\Temp"):
        if not os.path.isdir(d): continue
        for root, dirs, fs in os.walk(d):
            for f in fs:
                try:
                    fp = os.path.join(root, f)
                    if time.time() - os.path.getmtime(fp) < 86400: continue
                    sz = os.path.getsize(fp); os.unlink(fp); freed += sz; files += 1
                except Exception: continue
    audit("clean_temp", "%d files, %s" % (files, human_b(freed)))
    return files, freed

def act_msg(text):
    if IS_WIN: run_cmd(["msg", "*", text])
    audit("msg", "characters=%d" % len(text)); return True

def act_logoff(sid):
    sid = str(sid).strip()
    if not sid.isdigit() or len(sid) > 10:
        return False, "invalid session ID"
    rc, out = run_cmd(["logoff", str(sid)])
    audit("logoff", "session=%s rc=%d" % (sid, rc)); return rc == 0, out[:150]

def act_service(name, action):
    name = str(name)
    if not name or len(name) > 128 or not all(c.isalnum() or c in "_.-$ " for c in name):
        return False, "invalid service name"
    if action == "restart":
        rc1, o1 = run_cmd(["net", "stop", name], timeout=60)
        rc2, o2 = run_cmd(["net", "start", name], timeout=60)
        ok = rc2 == 0; out = (o1 + o2)[-250:]
    elif action == "start":
        rc, out = run_cmd(["net", "start", name], timeout=60); ok = rc == 0
    elif action == "stop":
        rc, out = run_cmd(["net", "stop", name], timeout=60); ok = rc == 0
    else:
        rc, out = run_cmd(["sc", "query", name]); ok = rc == 0
    audit("service_%s" % action, name); return ok, out

def act_list_services():
    message = "Could not read Windows services. Check permissions and retry."
    try:
        rc, out = run_cmd(["powershell", "-NoProfile", "-Command",
                           "$ErrorActionPreference='Stop'; Get-Service | Where-Object {$_.StartType -ne 'Disabled'} | "
                           "Sort-Object {$_.Status -ne 'Running'}, DisplayName | "
                           "Select-Object -First 80 Status,Name,DisplayName | ConvertTo-Json -Compress"], timeout=40)
    except Exception:
        raise RuntimeError(message) from None
    if rc != 0:
        raise RuntimeError(message)
    try:
        items = json.loads(out) if out.strip() else []
        if isinstance(items, dict): items = [items]
        if not isinstance(items, list) or any(not isinstance(i, dict) or not isinstance(i.get("Name"), str) or not i["Name"] for i in items):
            raise ValueError("invalid service data")
        return [{"status": i.get("Status"), "name": i.get("Name"), "display": i.get("DisplayName")} for i in items]
    except Exception:
        raise RuntimeError(message) from None

def execution_permissions():
    monitor = bool(rdpm_config().get("exec_enabled", False))
    return {"monitor": monitor, "panel": bool(EXEC_ENABLED), "effective": monitor and bool(EXEC_ENABLED)}


def act_run_command(cmd, timeout=30):
    if not execution_permissions()["effective"]:
        audit("run_command BLOCKED", "sha256=" + hashlib.sha256(cmd.encode()).hexdigest()[:16]); return False, "Command execution is disabled. Settings shows both Bot and Panel permissions; both must be enabled."
    audit("run_command", "sha256=" + hashlib.sha256(cmd.encode()).hexdigest()[:16])
    try:
        timeout = max(1, min(60, int(timeout)))
        kw = dict(capture_output=True, timeout=timeout)
        if IS_WIN: kw["creationflags"] = NO_WINDOW
        r = subprocess.run(cmd, shell=True, **kw)
        out = ((r.stdout or b"") + (r.stderr or b"")).decode("utf-8", "replace")
        return r.returncode == 0, out[-4000:]
    except Exception as e:
        return False, repr(e)

def act_start_program(path, args=""):
    if not execution_permissions()["effective"]:
        return False, "Program execution is disabled. Enable both Bot and Panel command execution in Settings."
    path = os.path.abspath(os.path.expandvars(str(path).strip().strip('"')))
    if not os.path.isfile(path):
        return False, "executable path does not exist"
    audit("start_program", path[:200])
    try:
        kw = {}
        if IS_WIN: kw["creationflags"] = 0x00000008  # DETACHED_PROCESS
        argv = [path] + shlex.split(str(args), posix=False)
        subprocess.Popen(argv, shell=False, **kw)
        return True, "started"
    except Exception as e:
        return False, repr(e)

def act_screenshot():
    audit("screenshot", "")
    try:
        from PIL import ImageGrab
    except ImportError:
        return None, "pillow is required; install dependencies before starting"
    os.makedirs(SHOT_DIR, exist_ok=True)
    fp = os.path.join(SHOT_DIR, "shot_%s.png" % secrets.token_hex(8))
    img = ImageGrab.grab(all_screens=True)
    img.save(fp)
    shots = sorted((os.path.join(SHOT_DIR, x) for x in os.listdir(SHOT_DIR)),
                   key=lambda x: os.path.getmtime(x), reverse=True)
    for old in shots[10:]:
        try: os.remove(old)
        except OSError: pass
    return fp, None

def act_sysinfo():
    u = psutil.virtual_memory(); d = []
    for p in psutil.disk_partitions(all=False):
        try:
            du = psutil.disk_usage(p.mountpoint)
            d.append({"dev": p.device, "total": du.total, "free": du.free})
        except Exception: pass
    import platform as pf
    return {"hostname": socket.gethostname(), "os": "%s %s" % (pf.system(), pf.release()),
            "version": pf.version(), "arch": pf.machine(), "python": pf.python_version(),
            "cpu_model": pf.processor() or "unknown", "cores": psutil.cpu_count(),
            "ram_total": u.total, "boot": psutil.boot_time(),
            "uptime_s": time.time() - psutil.boot_time(), "disks": d,
            "external_ip": next((ip for nic in LIVE.get("nics", [])
                                 for ip in nic.get("ips", [])), None)}

def act_netstat(limit=60):
    rows = []
    for c in psutil.net_connections(kind="tcp"):
        if c.status != psutil.CONN_ESTABLISHED or not c.raddr: continue
        proc = ""
        try:
            if c.pid: proc = psutil.Process(c.pid).name()
        except Exception: pass
        rows.append({"l": "%s:%s" % (c.laddr.ip, c.laddr.port), "r": "%s:%s" % (c.raddr.ip, c.raddr.port),
                     "pid": c.pid, "proc": proc})
        if len(rows) >= limit: break
    return rows


_bandwidth_connections_lock = threading.Lock()
_bandwidth_connections_cache = None


def bandwidth_connections():
    """Bounded, cached socket activity; these are counts, never byte estimates."""
    global _bandwidth_connections_cache
    with _bandwidth_connections_lock:
        if _bandwidth_connections_cache and time.time() - _bandwidth_connections_cache["captured_at"] < 10:
            return _bandwidth_connections_cache
        sockets = psutil.net_connections(kind="inet")
        rows, processes, names = [], {}, {}
        for conn in sockets:
            pid = conn.pid
            if pid not in names:
                try:
                    names[pid] = psutil.Process(pid).name() if pid else "System / unavailable"
                except (psutil.NoSuchProcess, psutil.AccessDenied):
                    names[pid] = "Unavailable"
            key = str(pid) if pid is not None else "unknown"
            proc = processes.setdefault(key, {"pid": pid, "name": names[pid], "connections": 0, "established": 0})
            proc["connections"] += 1
            proc["established"] += int(conn.status == psutil.CONN_ESTABLISHED)
            if len(rows) < 200:
                def address(value):
                    return ("[%s]:%s" if ":" in value.ip else "%s:%s") % (value.ip, value.port) if value else ""
                rows.append({"pid": pid, "process": names[pid],
                             "protocol": "TCP" if conn.type == socket.SOCK_STREAM else "UDP",
                             "local": address(conn.laddr), "remote": address(conn.raddr),
                             "state": conn.status if conn.status != psutil.CONN_NONE else "—"})
        result = {"captured_at": time.time(), "items": rows, "total": len(sockets),
                  "truncated": len(sockets) > len(rows),
                  "processes": sorted(processes.values(), key=lambda p: -p["connections"])[:50]}
        _bandwidth_connections_cache = result
        return result

def act_reboot():
    audit("reboot", "requested")
    rc, _out = run_cmd(["shutdown", "/r", "/t", "5"])
    return rc == 0

def act_shutdown():
    audit("shutdown", "requested")
    rc, _out = run_cmd(["shutdown", "/s", "/t", "5"])
    return rc == 0


def backup_info():
    """Return a bounded, secret-free backup status snapshot."""
    cfg = load_json(os.path.join(BACKUP_DIR, "config.json"), {})
    last = load_json(os.path.join(BACKUP_DIR, "logs", "last_run.json"), {})
    worker = load_json(BACKUP_STATUS, {})
    items = []
    local_dir = os.path.join(BACKUP_DIR, "local_backups")
    try:
        names = sorted(os.listdir(local_dir), reverse=True)
        for name in names:
            path = os.path.join(local_dir, name)
            if not name.startswith("Backup_") or not os.path.isfile(path):
                continue
            items.append({"name": name, "size": os.path.getsize(path),
                          "modified": os.path.getmtime(path)})
            if len(items) >= 10:
                break
    except OSError:
        pass
    recent = []
    logs = os.path.join(BACKUP_DIR, "logs")
    try:
        log_files = sorted((os.path.join(logs, x) for x in os.listdir(logs)
                            if x.startswith("backup_") and x.endswith(".log")),
                           key=os.path.getmtime, reverse=True)
        if log_files:
            with open(log_files[0], "r", encoding="utf-8", errors="replace") as f:
                recent = list(collections.deque((x.rstrip() for x in f), maxlen=30))
    except OSError:
        pass
    bcfg, scfg, ccfg = cfg.get("backup", {}), cfg.get("schedule", {}), cfg.get("cloud", {})
    progress = load_json(os.path.join(BACKUP_CONTROL_DIR, "progress.json"), {}) or {}
    return {"installed": os.path.isfile(os.path.join(BACKUP_DIR, "app", "main.py")),
            "worker": worker, "last": last, "items": items, "recent_log": recent,
            "progress": progress,
            "settings": {"engine": bcfg.get("engine", "zip"),
                         "sources": len(bcfg.get("sources", [])),
                         "schedule_enabled": bool(scfg.get("enabled", False)),
                         "schedule_time": scfg.get("time", ""),
                         "cloud_destinations": len(ccfg.get("remotes", [])),
                         "keep_local_copies": bcfg.get("keep_local_copies", 1),
                         "config_version": (cfg.get("_meta") or {}).get("version", 0),
                         "config_revision": (cfg.get("_meta") or {}).get("revision", 0),
                         "drill_enabled": bool((cfg.get("restore_drill") or {}).get("enabled")),
                         "drill_interval_days": (cfg.get("restore_drill") or {}).get("interval_days", 7)}}


def act_backup_now():
    """Queue a single validated request for the isolated SYSTEM worker."""
    if not os.path.isfile(os.path.join(BACKUP_DIR, "app", "main.py")):
        return False, "backup component is not installed"
    os.makedirs(BACKUP_CONTROL_DIR, exist_ok=True)
    lock_path = os.path.join(BACKUP_CONTROL_DIR, "request.lock")
    # Clear a lock file abandoned by a crash so "Backup now" is not blocked
    # forever; a live request is consumed by the worker within seconds.
    try:
        if os.path.exists(lock_path) and time.time() - os.path.getmtime(lock_path) > 120:
            os.remove(lock_path)
    except OSError:
        pass
    fd = None
    try:
        fd = os.open(lock_path, os.O_CREAT | os.O_EXCL | os.O_WRONLY)
        if os.path.exists(BACKUP_REQUEST):
            # Drop a request the worker never picked up (for example it was down).
            req = load_json(BACKUP_REQUEST, {}) or {}
            if time.time() - float(req.get("created", 0) or 0) > 3600:
                try:
                    os.remove(BACKUP_REQUEST)
                except OSError:
                    pass
        if os.path.exists(BACKUP_REQUEST):
            return False, "a backup request is already pending"
        request_id = secrets.token_urlsafe(18)
        atomic_write(BACKUP_REQUEST, {"version": 1, "id": request_id,
                                     "action": "backup", "created": time.time(),
                                     "requested_by": "webconsole"})
        audit("backup_now", "request=" + request_id[:10])
        return True, request_id
    except FileExistsError:
        return False, "another backup request is being queued"
    except Exception as e:
        return False, repr(e)
    finally:
        if fd is not None:
            os.close(fd)
            try: os.remove(lock_path)
            except OSError: pass


def act_backup_gui():
    """Open the fixed backup settings GUI in the current user session."""
    script = os.path.join(BACKUP_DIR, "app", "main.py")
    if not os.path.isfile(script):
        return False, "backup component is not installed"
    try:
        subprocess.Popen([sys.executable, script], cwd=os.path.dirname(script), shell=False)
        audit("backup_gui", script)
        return True, "backup settings opened"
    except Exception as e:
        return False, repr(e)


def panel_request(action, args=None, timeout=25):
    """Use an isolated result slot for each request; unrelated reads do not queue."""
    deadline = time.monotonic() + timeout
    rid = secrets.token_hex(16)
    os.makedirs(MONITOR_CONTROL_DIR, exist_ok=True)
    request = os.path.join(MONITOR_CONTROL_DIR, "request-" + rid + ".json")
    result = os.path.join(MONITOR_CONTROL_DIR, "result-" + rid + ".json")
    try:
        atomic_write(request, {"id": rid, "action": action, "args": args or {},
                               "created": time.time(), "expires": time.time() + timeout})
        while time.monotonic() < deadline:
            res = load_json(result, {})
            if res.get("id") == rid:
                return bool(res.get("ok")), res.get("out")
            time.sleep(0.1)
        return False, "timed out waiting for the monitor"
    finally:
        for path in (request, result):
            try:
                os.remove(path)
            except FileNotFoundError:
                pass


def _backup_module(name):
    import importlib
    path = os.path.join(BACKUP_DIR, "app")
    if path not in sys.path:
        sys.path.insert(0, path)
    return importlib.import_module(name)


def act_restore(name):
    """Restore one archive into an isolated folder under the suite root."""
    name = str(name).strip()
    if not name or "/" in name or "\\" in name or name.startswith("."):
        return False, "invalid archive name"
    try:
        restore_mod = _backup_module("restore")
        config_manager = _backup_module("config_manager")
        cfg = config_manager.load_config()
        password = (cfg.get("backup", {}).get("archive_password") or "").strip()
        entry = next((x for x in restore_mod.list_backups() if x["name"] == name), None)
        if not entry:
            return False, "archive not found"
        # A fresh, unique folder per restore so a repeat never overwrites.
        dest = restore_mod.new_restore_dir(os.path.join(RDPDIR, "restore"), name)
        res = restore_mod.restore_archive(entry["path"], dest, password=password)
        audit("restore", "%s -> %s (%s)" % (name, dest, res.get("status")))
        return res.get("status") == "ok", res.get("message", "")
    except Exception as e:
        return False, repr(e)


def act_drill():
    """Restore the newest archive into an isolated folder and verify it."""
    try:
        restore_mod = _backup_module("restore")
        config_manager = _backup_module("config_manager")
        cfg = config_manager.load_config()
        dest = (cfg.get("restore_drill", {}) or {}).get("dest", "")
        res = restore_mod.run_drill(cfg, dest, log=lambda *a, **k: None)
        audit("drill", str(res.get("status")))
        return res.get("status") == "ok", res.get("message", "")
    except Exception as e:
        return False, repr(e)


# ---------------------------------------------------------------- install / uninstall
def external_ip():
    for srv in ("https://api.ipify.org", "https://ifconfig.me/ip"):
        try:
            import urllib.request
            return urllib.request.urlopen(srv, timeout=8).read().decode().strip()
        except Exception: continue
    return None

def is_admin():
    try:
        return bool(ctypes.windll.shell32.IsUserAnAdmin()) if IS_WIN else os.geteuid() == 0
    except Exception:
        return False


def parse_allowed_ips(raw):
    out = []
    for item in (raw or "").split(","):
        item = item.strip()
        if not item:
            continue
        try:
            out.append(str(ipaddress.ip_network(item, strict=False)))
        except ValueError:
            raise ValueError("invalid allowed IP/network: " + item)
    return out


# ---------------------------------------------------------------- remote mode
TLS_DIR = os.path.join(BASE_DIR, "tls")
DEFAULT_CERT = os.path.join(TLS_DIR, "panel.crt.pem")
DEFAULT_KEY = os.path.join(TLS_DIR, "panel.key.pem")


def local_ipv4s():
    """Non-loopback IPv4 addresses on this host (works on any RDP/machine)."""
    ips = set()
    try:
        for _name, addrs in psutil.net_if_addrs().items():
            for a in addrs:
                if getattr(a, "family", None) == socket.AF_INET and getattr(a, "address", ""):
                    if not a.address.startswith("127."):
                        ips.add(a.address)
    except Exception:
        pass
    return sorted(ips)


def ensure_tls_cert(extra_hosts=None):
    """Create a self-signed TLS certificate for the panel when one is missing."""
    os.makedirs(TLS_DIR, exist_ok=True)
    cert, key = DEFAULT_CERT, DEFAULT_KEY
    if os.path.isfile(cert) and os.path.isfile(key):
        return cert, key
    from cryptography import x509
    from cryptography.x509.oid import NameOID
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import rsa
    import datetime as _dt
    key_obj = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    name = x509.Name([
        x509.NameAttribute(NameOID.COMMON_NAME, socket.gethostname() or "RDPWebConsole"),
        x509.NameAttribute(NameOID.ORGANIZATION_NAME, "RDPWebConsole"),
    ])
    dns = {"localhost", socket.gethostname(), socket.getfqdn()}
    ips = {"127.0.0.1"}
    ips.update(local_ipv4s())
    for h in (extra_hosts or []):
        h = str(h).strip()
        if not h:
            continue
        try:
            ipaddress.ip_address(h); ips.add(h)
        except ValueError:
            dns.add(h)
    try:
        pub = external_ip()
        if pub:
            ips.add(pub)
    except Exception:
        pass
    san = [x509.DNSName(d) for d in sorted(x for x in dns if x)]
    san += [x509.IPAddress(ipaddress.ip_address(i)) for i in sorted(ips)]
    now = _dt.datetime.now(_dt.timezone.utc)
    crt = (x509.CertificateBuilder()
           .subject_name(name).issuer_name(name)
           .public_key(key_obj.public_key())
           .serial_number(x509.random_serial_number())
           .not_valid_before(now - _dt.timedelta(days=1))
           .not_valid_after(now + _dt.timedelta(days=825))
           .add_extension(x509.SubjectAlternativeName(san), critical=False)
           .add_extension(x509.BasicConstraints(ca=True, path_length=None), critical=True)
           .sign(key_obj, hashes.SHA256()))
    with open(cert, "wb") as f:
        f.write(crt.public_bytes(serialization.Encoding.PEM))
    with open(key, "wb") as f:
        f.write(key_obj.private_bytes(serialization.Encoding.PEM,
                                      serialization.PrivateFormat.TraditionalOpenSSL,
                                      serialization.NoEncryption()))
    try:
        if not harden_file(key):
            raise PermissionError("could not protect TLS private-key ACL")
    except Exception:
        os.remove(key)
        raise
    return cert, key


def rdp_client_ips():
    """Source IPs of the live RDP sessions (the people who should reach the panel)."""
    try:
        port = int(rdpm_config().get("rdp_port", 3389))
    except (TypeError, ValueError):
        port = 3389
    ips = set()
    try:
        for c in psutil.net_connections(kind="tcp"):
            if c.status != "ESTABLISHED" or not c.laddr or not c.raddr:
                continue
            if c.laddr.port == port and c.raddr.ip and not c.raddr.ip.startswith("127."):
                ips.add(c.raddr.ip)
    except Exception:
        pass
    return sorted(ips)


def default_allowed_ips():
    """Sensible allow-list: loopback + Tailscale + the live RDP client IPs."""
    allowed = {"127.0.0.1/32", "::1/128", "100.64.0.0/10"}
    for ip in local_ipv4s():
        allowed.add(ip + "/32")
    for ip in rdp_client_ips():
        allowed.add(ip + "/32")
    return sorted(allowed)


def firewall_rule_present(name):
    """Return True/False for a rule, or None when the query itself failed."""
    script = ("$ErrorActionPreference='Stop'; "
              "try { $rules=@(Get-NetFirewallRule -DisplayName '" +
              name.replace("'", "''") + "' -ErrorAction Stop) } "
              "catch { if ($_.FullyQualifiedErrorId -like 'CmdletizationQuery_NotFound*') "
              "{ Write-Output 0; exit 0 }; throw }; "
              "Write-Output $rules.Count")
    rc, out = run_cmd(["powershell", "-NoProfile", "-Command", script], timeout=60)
    text = (out or "").strip()
    if rc == 0 and text.isdigit():
        return int(text) > 0
    return None


def firewall_apply(allowed, port):
    rc, out = run_cmd(["netsh", "advfirewall", "firewall", "delete", "rule",
                       "name=%s" % RULE_NAME])
    if rc != 0:
        # Deleting a missing rule is a normal first run; any other failure must
        # not be followed by adding a second, broader rule.
        present = firewall_rule_present(RULE_NAME)
        if present is None:
            return False, "could not verify removal of the previous firewall rule: " + (out or "").strip()[:300]
        if present:
            return False, "previous firewall rule could not be removed: " + (out or "").strip()[:300]
    # netsh rejects /0 networks. Expand full-family scopes into two /1s
    # rather than using "any", which would also open the other IP family.
    scopes = []
    for item in allowed:
        network = ipaddress.ip_network(item, strict=False)
        if network.prefixlen == 0:
            scopes.extend(str(subnet) for subnet in network.subnets(prefixlen_diff=1))
        else:
            scopes.append(str(network))
    remoteip = ",".join(scopes)
    rc, out = run_cmd(["netsh", "advfirewall", "firewall", "add", "rule",
                       "name=%s" % RULE_NAME, "dir=in", "action=allow",
                       "protocol=TCP", "localport=%d" % int(port),
                       "remoteip=%s" % remoteip])
    return rc == 0, out


def firewall_remove():
    rc, out = run_cmd(["netsh", "advfirewall", "firewall", "delete", "rule",
                       "name=%s" % RULE_NAME])
    if rc == 0:
        return True, out
    present = firewall_rule_present(RULE_NAME)
    if present is False:
        return True, out
    if present is None:
        return False, "could not verify firewall rule removal: " + (out or "").strip()[:300]
    return False, "firewall rule could not be removed: " + (out or "").strip()[:300]


def restart_running_instance():
    """Stop the live server so the supervisor restarts it on the new bind."""
    try:
        pid = int(open(PID_FILE, encoding="ascii").read().strip())
    except (OSError, ValueError):
        return False
    try:
        p = psutil.Process(pid)
        if os.path.abspath(__file__).lower() in " ".join(p.cmdline()).lower():
            p.terminate()
            try:
                p.wait(timeout=10)
            except Exception:
                pass
            return True
    except Exception:
        pass
    return False


def remote_status():
    bind = STATE.get("bind", "127.0.0.1")
    remote = bind not in ("127.0.0.1", "::1", "localhost")
    port = STATE.get("port", 8399)
    scheme = "https" if remote else "http"
    urls = ["%s://127.0.0.1:%d/" % (scheme, port)]
    if remote:
        for ip in local_ipv4s():
            urls.append("%s://%s:%d/" % (scheme, ip, port))
        try:
            pub = external_ip()
        except Exception:
            pub = None
        if pub:
            urls.append("%s://%s:%d/" % (scheme, pub, port))
    urls = list(dict.fromkeys(urls))
    return {"remote": remote, "bind": bind, "port": port, "scheme": scheme,
            "allowed_ips": STATE.get("allowed_ips", []), "urls": urls}


def do_remote_enable(allowed=None):
    if IS_WIN and not is_admin():
        print("Remote mode requires an Administrator terminal.")
        return 1
    if not harden_private_storage():
        print("Could not protect the WebConsole directory ACL.")
        return 1
    try:
        cert, key = ensure_tls_cert()
    except Exception as e:
        print("Could not create the TLS certificate: %r" % e)
        return 1
    if allowed:
        raw = ",".join(allowed) if isinstance(allowed, (list, tuple)) else str(allowed)
        try:
            allowed = parse_allowed_ips(raw)
        except ValueError as e:
            print(e); return 1
    else:
        allowed = parse_allowed_ips(",".join(default_allowed_ips()))
    if not allowed:
        print("At least one allowed IP is required.")
        return 1
    previous = dict(STATE)
    STATE.update({"bind": "0.0.0.0", "port": PORT, "tls_cert": cert,
                  "tls_key": key, "allowed_ips": allowed})
    try:
        atomic_write(STATE_FILE, STATE)
        if not harden_file(STATE_FILE):
            raise PermissionError("could not protect state-file ACL")
    except Exception as e:
        STATE.clear(); STATE.update(previous)
        print("State update failed: %r" % e); return 1
    ok, out = firewall_apply(allowed, PORT)
    if not ok:
        restore_install_state(previous)
        print("Firewall setup failed; settings restored: " + out.strip()[:300]); return 1
    restart_running_instance()
    print("Remote mode enabled (https on 0.0.0.0:%d)." % PORT)
    print("Allowed: " + ", ".join(allowed))
    for u in remote_status()["urls"]:
        print("  " + u)
    return 0


def do_remote_disable():
    if IS_WIN and not is_admin():
        print("Remote mode requires an Administrator terminal.")
        return 1
    STATE.update({"bind": "127.0.0.1", "tls_cert": "", "tls_key": "",
                  "allowed_ips": []})
    atomic_write(STATE_FILE, STATE); harden_file(STATE_FILE)
    ok, out = firewall_remove()
    # Restart onto loopback even when the rule removal failed, so the panel is
    # not left publicly bound, but never report a clean disable in that case.
    restart_running_instance()
    if not ok:
        print("Remote mode bind reset to 127.0.0.1, but firewall cleanup failed: "
              + (out or "").strip()[:300])
        return 1
    print("Remote mode disabled; bind reset to 127.0.0.1.")
    return 0


def do_remote_allow(items, add=True):
    if IS_WIN and not is_admin():
        print("Remote mode requires an Administrator terminal.")
        return 1
    try:
        new = [str(x) for x in parse_allowed_ips(",".join(items))]
    except ValueError as e:
        print(e); return 1
    current = list(STATE.get("allowed_ips", []))
    if add:
        current = sorted(set(current) | set(new))
    else:
        current = sorted(set(current) - set(new))
    if not current:
        print("Refusing to leave an empty allow-list; use remote-disable instead.")
        return 1
    previous = dict(STATE)
    STATE["allowed_ips"] = current
    atomic_write(STATE_FILE, STATE)
    if not harden_file(STATE_FILE):
        restore_install_state(previous)
        print("Could not protect the state-file ACL.")
        return 1
    if STATE.get("bind") not in ("127.0.0.1", "::1", "localhost"):
        ok, out = firewall_apply(current, STATE.get("port", PORT))
        if not ok:
            restore_install_state(previous)
            print("Firewall setup failed; settings restored: " + out.strip()[:300])
            return 1
    restart_running_instance()
    print("Allowed IPs: " + ", ".join(current))
    return 0


def restore_install_state(previous):
    """Best-effort rollback for a failed install or upgrade."""
    STATE.clear(); STATE.update(previous)
    atomic_write(STATE_FILE, STATE)
    harden_file(STATE_FILE)
    run_cmd(["netsh", "advfirewall", "firewall", "delete", "rule",
             "name=%s" % RULE_NAME])
    old_bind = previous.get("bind", "127.0.0.1")
    old_allowed = previous.get("allowed_ips", [])
    if old_bind not in ("127.0.0.1", "::1", "localhost") and old_allowed:
        run_cmd(["netsh", "advfirewall", "firewall", "add", "rule",
                 "name=%s" % RULE_NAME, "dir=in", "action=allow", "protocol=TCP",
                 "localport=%d" % int(previous.get("port", 8399)),
                 "remoteip=%s" % ",".join(old_allowed)])


def do_install(port, remote=False):
    global BIND, PORT
    if IS_WIN and not is_admin():
        print("Install requires an Administrator terminal.")
        return 1
    if not harden_private_storage():
        print("Could not protect the WebConsole directory ACL.")
        return 1
    previous = dict(STATE)
    if remote:
        cert = os.environ.get("RDPWC_TLS_CERT", STATE.get("tls_cert", ""))
        key = os.environ.get("RDPWC_TLS_KEY", STATE.get("tls_key", ""))
        try:
            allowed = parse_allowed_ips(os.environ.get(
                "RDPWC_ALLOWED_IPS", ",".join(STATE.get("allowed_ips", []))))
        except ValueError as e:
            print(e); return 1
        if not os.path.isfile(cert) or not os.path.isfile(key) or not allowed:
            print("Remote mode refused. It requires TLS files and an IP allow-list:")
            print("  set RDPWC_TLS_CERT=C:\\path\\cert.pem")
            print("  set RDPWC_TLS_KEY=C:\\path\\key.pem")
            print("  set RDPWC_ALLOWED_IPS=203.0.113.5/32")
            return 1
        STATE.update({"bind": "0.0.0.0", "port": port, "tls_cert": cert,
                      "tls_key": key, "allowed_ips": allowed})
        if not harden_file(key):
            print("Could not protect the TLS private-key ACL.")
            return 1
        BIND, PORT = "0.0.0.0", port
    else:
        STATE.update({"bind": "127.0.0.1", "port": port,
                      "tls_cert": "", "tls_key": "", "allowed_ips": []})
        BIND, PORT = "127.0.0.1", port
    try:
        atomic_write(STATE_FILE, STATE)
        if not harden_file(STATE_FILE):
            raise PermissionError("could not protect state-file ACL")
    except Exception as e:
        STATE.clear(); STATE.update(previous)
        print("State update failed: %r" % e)
        return 1
    print("[1/4] bind set to %s ..." % BIND)
    print("[2/4] firewall rule ...")
    stale_ok, stale_out = firewall_remove()
    if not stale_ok:
        restore_install_state(previous)
        print("Firewall cleanup failed; settings restored: " + stale_out.strip()[:300]); return 1
    if remote:
        rc, out = run_cmd(["netsh", "advfirewall", "firewall", "add", "rule", "name=%s" % RULE_NAME,
                           "dir=in", "action=allow", "protocol=TCP", "localport=%d" % port,
                           "remoteip=%s" % ",".join(STATE["allowed_ips"])])
        if rc != 0:
            restore_install_state(previous)
            print("Firewall setup failed; settings restored: " + out.strip()[:300]); return 1
    else:
        rc, out = 0, "local-only; no firewall opening"
    print("      ", "OK" if rc == 0 else out.strip()[:120])
    print("[3/4] scheduled task at logon ...")
    py = sys.executable
    script = os.path.join(BASE_DIR, "RDPWebConsole.py")
    rc, out = run_cmd(["schtasks", "/Create", "/F", "/TN", TASK_NAME, "/SC", "ONLOGON", "/RL", "HIGHEST",
                       "/TR", '"%s" "%s" --run' % (py, script)])
    print("      ", "OK" if rc == 0 else out.strip()[:200])
    if rc != 0:
        if remote:
            run_cmd(["netsh", "advfirewall", "firewall", "delete", "rule",
                     "name=%s" % RULE_NAME])
        restore_install_state(previous)
        print("Scheduled task setup failed; settings/firewall restored: " + out.strip()[:300]); return 1
    print("[4/4] done.")
    ip = external_ip() or "<YOUR_SERVER_IP>" if remote else "127.0.0.1"
    scheme = "https" if remote else "http"
    print("=" * 62)
    print("  CONSOLE: %s://%s:%d/" % (scheme, ip, PORT))
    print("  LOGIN TOKEN (store securely): %s" % TOKEN)
    print("=" * 62)
    print("  Token is entered on the login screen and is never placed in the URL.")
    return 0

def do_uninstall():
    was_remote = STATE.get("bind") not in ("127.0.0.1", "::1", "localhost")
    run_cmd(["schtasks", "/End", "/TN", TASK_NAME])
    try:
        pid = int(open(PID_FILE, encoding="ascii").read().strip())
        p = psutil.Process(pid)
        cmdline = " ".join(p.cmdline())
        script = os.path.abspath(__file__)
        if script.lower() in cmdline.lower():
            p.terminate()
            p.wait(timeout=10)
    except (OSError, ValueError, psutil.Error):
        pass
    rc1, out1 = run_cmd(["schtasks", "/Delete", "/F", "/TN", TASK_NAME])
    fire_ok, fire_out = firewall_remove()
    STATE.update({"bind": "127.0.0.1", "tls_cert": "", "tls_key": "",
                  "allowed_ips": []})
    atomic_write(STATE_FILE, STATE)
    harden_file(STATE_FILE)
    if rc1 != 0:
        print("task removal failed: " + out1[-300:])
    if not fire_ok and was_remote:
        print("firewall removal failed: " + fire_out[-300:])
    print("uninstall finished; bind reset to 127.0.0.1")
    return 0 if rc1 == 0 and (fire_ok or not was_remote) else 1


_web_mutex = None


def acquire_instance_lock():
    global _web_mutex
    if not IS_WIN:
        return True
    name = "Global\\RDPWebConsole_" + hashlib.sha256(
        BASE_DIR.lower().encode()).hexdigest()[:20]
    k = ctypes.windll.kernel32
    k.CreateMutexW.restype = ctypes.c_void_p
    k.CreateMutexW.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_wchar_p]
    k.CloseHandle.argtypes = [ctypes.c_void_p]
    handle = k.CreateMutexW(None, False, name)
    if not handle:
        return False
    if k.GetLastError() == 183:
        k.CloseHandle(handle)
        return False
    _web_mutex = handle
    return True


def remote_security_config():
    cert = os.environ.get("RDPWC_TLS_CERT", STATE.get("tls_cert", ""))
    key = os.environ.get("RDPWC_TLS_KEY", STATE.get("tls_key", ""))
    allowed = STATE.get("allowed_ips", [])
    if BIND not in ("127.0.0.1", "::1", "localhost"):
        if not os.path.isfile(cert) or not os.path.isfile(key) or not allowed:
            raise RuntimeError("non-loopback bind requires TLS cert/key and allowed_ips")
    return cert, key


# ---------------------------------------------------------------- HTTP
def client_allowed(addr):
    try:
        ip = ipaddress.ip_address(addr)
        if BIND in ("127.0.0.1", "::1", "localhost"):
            return ip.is_loopback
        networks = [ipaddress.ip_network(x, strict=False)
                    for x in STATE.get("allowed_ips", [])]
        return any(ip in net for net in networks)
    except ValueError:
        return False


def login_rate_limited(addr):
    now = time.time()
    with _login_lock:
        dq = _login_attempts[addr]
        while dq and now - dq[0] > 300:
            dq.popleft()
        return len(dq) >= 10


def login_record_failure(addr):
    with _login_lock:
        _login_attempts[addr].append(time.time())


def login_clear_failures(addr):
    with _login_lock:
        _login_attempts.pop(addr, None)


def user_action_arguments(body):
    """Canonical arguments used for both confirmation and eventual dispatch."""
    op = str(body.get("op", ""))
    if op not in ("add", "enable", "disable", "delete", "password", "rename"):
        raise ValueError("invalid user operation")
    name = str(body.get("name", ""))
    value = str(body.get("value", ""))
    if not name or len(name) > 40 or len(value) > 64:
        raise ValueError("invalid user arguments")
    return {"op": op, "name": name, "value": value}


def user_confirmation_digest(args):
    """Bind a nonce to exact arguments without retaining plaintext passwords."""
    data = json.dumps(args, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return hmac.new(current_token().encode("utf-8"), data, hashlib.sha256).hexdigest()


def action_confirmation_digest(action, body):
    args = user_action_arguments(body) if action == "user" else confirmation_arguments(body)
    return user_confirmation_digest({"action": action, "arguments": args})


def operator_records():
    state = STATE if _NO_INIT else load_json(STATE_FILE, {})
    records = (state or {}).get("operators", {})
    if not isinstance(records, dict):
        return {}
    return {name: record for name, record in list(records.items())[:64]
            if isinstance(name, str) and re.fullmatch(r"[A-Za-z0-9_.-]{1,40}", name)
            and isinstance(record, dict)
            and re.fullmatch(r"[0-9a-f]{64}", str(record.get("token_sha256", "")))}


def authenticate_login(token):
    if hmac.compare_digest(str(token).encode("utf-8"), current_token().encode("utf-8")):
        return "owner", ""
    fingerprint = hashlib.sha256(str(token).encode("utf-8")).hexdigest()
    for name, record in operator_records().items():
        if isinstance(record, dict) and hmac.compare_digest(str(record.get("token_sha256", "")), fingerprint):
            return "operator:" + str(name), fingerprint
    return None, ""


def create_session(addr, actor="owner", credential_hash="", mobile=False, mobile_scope='monitoring:read'):
    sid, csrf = secrets.token_urlsafe(32), secrets.token_urlsafe(24)
    with _session_lock:
        now = time.time()
        for key in [k for k, v in _sessions.items() if v["expires"] < now]:
            del _sessions[key]
        while len(_sessions) >= MAX_SESSIONS:
            oldest = min(_sessions, key=lambda k: _sessions[k]["created"])
            del _sessions[oldest]
        _sessions[sid] = {"csrf": csrf, "created": now,
                          "expires": now + SESSION_TTL,
                          "addr": addr, "confirm": {}, "actor": actor,
                          "credential_hash": credential_hash, "mobile": mobile, "mobile_scope": mobile_scope}
    return sid, csrf


def verify_otp(otp, exp):
    """Atomically consume an unexpired signed login link once per server."""
    try:
        exp_i = int(exp)
    except (TypeError, ValueError):
        return False
    now = time.time()
    if exp_i < now:
        return False
    want = hmac.new(current_token().encode("utf-8"), str(exp_i).encode("ascii"),
                    hashlib.sha256).hexdigest()
    if not hmac.compare_digest(str(otp).encode("utf-8"), want.encode("ascii")):
        return False
    with _otp_lock:
        for used in [key for key, expires in _used_otps.items() if expires < now]:
            del _used_otps[used]
        if want in _used_otps:
            return False
        _used_otps[want] = exp_i
        return True


def path_in_roots(path, roots):
    # Compare case-insensitively on Windows so a differently-cased drive or
    # folder is not rejected as "outside approved roots".
    target = os.path.normcase(path)
    for root in roots:
        try:
            if os.path.commonpath([target, os.path.normcase(root)]) == os.path.normcase(root):
                return True
        except ValueError:
            continue
    return False


class LimitedThreadingHTTPServer(ThreadingHTTPServer):
    def __init__(self, *args, **kwargs):
        self._slots = threading.BoundedSemaphore(MAX_THREADS)
        self.tls_context = None
        if ":" in args[0][0]:
            self.address_family = socket.AF_INET6
        super().__init__(*args, **kwargs)

    def service_actions(self):
        _mobile_files.expire()

    def process_request(self, request, client_address):
        if not self._slots.acquire(blocking=False):
            request.close()
            return
        try:
            super().process_request(request, client_address)
        except Exception:
            self._slots.release()
            raise

    def process_request_thread(self, request, client_address):
        try:
            if self.tls_context is not None:
                request.settimeout(15)
                try:
                    request = self.tls_context.wrap_socket(request, server_side=True)
                except (OSError, ssl.SSLError):
                    request.close()
                    return
            super().process_request_thread(request, client_address)
        finally:
            self._slots.release()


def passkey_mode():
    return STATE.get("auth_mode") == "passkey"


_passkey_store = None
_passkey_store_lock = threading.Lock()


def passkey_store():
    global _passkey_store
    with _passkey_store_lock:
        origin = STATE.get("passkey_origin", "")
        path = STATE.get("passkey_db", "")
        if not origin or not path:
            raise ValueError("Passkey TEST configuration is incomplete")
        if _passkey_store is None or _passkey_store.origin != origin or str(_passkey_store.path) != path:
            from passkey_auth import Passkeys
            _passkey_store = Passkeys(path, origin)
        return _passkey_store


class Handler(BaseHTTPRequestHandler):
    server_version = "RDPWebConsole/2.0"
    protocol_version = "HTTP/1.1"

    def setup(self):
        super().setup()
        self.connection.settimeout(15)

    def log_message(self, *a): pass

    def _json(self, code, obj, headers=None):
        self._finish_usage(code, obj)
        body = json.dumps(obj, ensure_ascii=False, default=str).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        for key, value in (headers or {}).items():
            self.send_header(key, value)
        self._security_headers()
        self.end_headers()
        self.wfile.write(body)

    def _finish_usage(self, code, obj):
        context = getattr(self, "_usage_context", None)
        if context is None:
            return
        self._usage_context = None
        status = "ok" if code < 400 and obj.get("ok") is not False and not obj.get("error") else (
            "failed" if code >= 500 or obj.get("ok") is False else "denied")
        try:
            append_event(USAGE_FILE, source="webconsole", actor=context["actor"],
                         action=context["action"], status=status, session=context.get("session", ""),
                         request_id=context["request_id"],
                         duration_ms=(time.monotonic() - context["started"]) * 1000)
        except Exception as exc:
            print(f"[audit] Usage recording failed: {type(exc).__name__}", file=sys.stderr)

    def _security_headers(self):
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("X-Frame-Options", "DENY")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("Permissions-Policy", "camera=(), microphone=(), geolocation=()")
        if self._secure_request():
            self.send_header("Strict-Transport-Security", "max-age=31536000")
        self.send_header("Content-Security-Policy",
                         "default-src 'self'; script-src 'self' 'unsafe-inline'; "
                         "style-src 'self' 'unsafe-inline'; img-src 'self' data:; "
                         "connect-src 'self'; object-src 'none'; frame-src 'none'; "
                         "media-src 'none'; worker-src 'none'; manifest-src 'none'; "
                         "font-src 'self'; frame-ancestors 'none'; base-uri 'none'; "
                         "form-action 'self'")

    def _proxy_context(self):
        configured=STATE.get('trusted_proxy_origin','')
        if not configured:
            return None
        try:
            return serve_context(bind=BIND,configured_origin=configured,
                peer=self.client_address[0],host=self.headers.get('Host',''),
                forwarded_proto=self.headers.get('X-Forwarded-Proto',''),
                forwarded_for=self.headers.get('X-Forwarded-For',''),
                origin=self.headers.get('Origin'),method=self.command)
        except ProxyRejected:
            return None

    def _secure_request(self):
        return isinstance(self.connection,ssl.SSLSocket) or self._proxy_context() is not None

    def _client_identity(self):
        context=self._proxy_context()
        return context.client_ip if context else self.client_address[0]

    def _host_ok(self):
        """Reject DNS-rebinding style requests by validating the Host header.

        Loopback mode only accepts loopback names. Remote mode accepts IP
        literals plus any hostnames explicitly listed in state["server_name"],
        so an attacker-controlled domain cannot be used to reach the panel.
        """
        if STATE.get("trusted_proxy_origin"):
            return len(self.headers.get_all("Host", [])) == 1 and self._proxy_context() is not None
        if len(self.headers.get_all('Host',[]))!=1:
            return False
        host = self.headers.get("Host", "").lower().strip()
        if host.startswith("["):
            name = host.split("]", 1)[0] + "]"
        else:
            name = host.split(":", 1)[0]
        if BIND in ("127.0.0.1", "::1", "localhost"):
            return name in ("127.0.0.1", "localhost", "[::1]")
        try:
            ipaddress.ip_address(name.strip("[]"))
            return True
        except ValueError:
            pass
        allowed_names = [n.strip().lower() for n in
                         str(STATE.get("server_name", "") or "").split(",") if n.strip()]
        return name in allowed_names

    def _session(self):
        if not passkey_mode():
            current_token()  # Token rotation revokes legacy sessions.
        try:
            cookie = SimpleCookie(self.headers.get("Cookie", ""))
            sid = cookie.get("rdpwc_session").value
        except Exception:
            return None, None
        with _session_lock:
            sess = _sessions.get(sid)
            if not sess or sess["expires"] < time.time() \
                    or sess["addr"] != self._client_identity():
                _sessions.pop(sid, None)
                return None, None
            actor = sess.get("actor", "owner")
            credential = sess.get("credential_hash", "")
            if passkey_mode() or credential.startswith("passkey:"):
                try:
                    active = credential.startswith("passkey:") and passkey_store().active(credential[8:], actor)
                except Exception:
                    active = False  # A missing/unreadable keystore cannot authorize a session.
                if not active:
                    _sessions.pop(sid, None)
                    return None, None
            elif actor.startswith("operator:"):
                record = operator_records().get(actor.split(":", 1)[1], {})
                expected = record.get("token_sha256", "") if isinstance(record, dict) else ""
                if not expected or not hmac.compare_digest(str(expected), sess.get("credential_hash", "")):
                    _sessions.pop(sid, None)
                    return None, None
            sess["expires"] = time.time() + SESSION_TTL
            return sid, sess

    def _authed(self):
        return self._session()[1] is not None

    def _mobile_enabled(self):
        local_test = (STATE.get('passkey_local_test') is True and BIND == '127.0.0.1'
                      and STATE.get('passkey_origin') == 'http://localhost:%s' % self.server.server_address[1]
                      and self.headers.get('Host') == 'localhost:%s' % self.server.server_address[1])
        return (passkey_mode() and mobile_pairing_enabled()
                and (self._secure_request() or local_test))

    def _mobile_get(self, path, query):
        if not self._mobile_enabled():
            return self._json(404, {'error': 'Native app pairing is not enabled.'})
        if path in ('/mobile/authorize', '/mobile/pair-phone'):
            page = 'mobile_authorize.html' if path == '/mobile/authorize' else 'mobile_pair_phone.html'
            try:
                with open(os.path.join(BASE_DIR, page), 'rb') as stream:
                    body = stream.read()
            except OSError:
                return self._json(404, {'error': 'App pairing page is not available.'})
            self.send_response(200)
            self.send_header('Content-Type', 'text/html; charset=utf-8')
            self.send_header('Content-Length', str(len(body)))
            self.send_header('Cache-Control', 'no-store')
            self._security_headers(); self.end_headers(); self.wfile.write(body)
            return
        sid, sess = self._session()
        if not sess:
            return self._json(401, {'error': 'Sign in with your approved passkey.'})
        if sess.get('actor') != 'owner' or (sess.get('mobile') and not (
                sess.get('mobile_scope') == 'administration' and path == '/api/mobile/v1/sessions')):
            return self._json(403, {'error': 'Owner browser session required.'})
        if path == '/api/mobile/v1/request':
            values = parse_qs(query).get('request', [])
            if len(values) != 1:
                return self._json(400, {'error': 'Start pairing from the Android app.'})
            try:
                data = _mobile_pairings.describe(values[0], self._client_identity(), STATE['passkey_origin'])
                return self._json(200, data)
            except PairingError as exc:
                return self._json(exc.status, {'error': str(exc)})
        if path == '/api/mobile/v1/sessions':
            with _session_lock:
                now = time.time()
                items = [{'id': hashlib.sha256(key.encode()).hexdigest()[:24],
                          'created': row['created'], 'expires': row['expires'], 'scope': row.get('mobile_scope', 'monitoring:read')}
                         for key, row in _sessions.items() if row.get('mobile') and row['expires'] > now
                         and row.get('credential_hash') == sess.get('credential_hash')]
            return self._json(200, {'items': items})
        return self._json(404, {'error': 'Unknown mobile operation.'})

    def _mobile_post(self, path, body):
        if not self._mobile_enabled():
            return self._json(404, {'error': 'Native app pairing is not enabled.'})
        origin, addr = STATE['passkey_origin'], self._client_identity()
        if self.headers.get('Origin') != origin:
            return self._json(403, {'error': 'App request origin rejected.'})
        try:
            if path == '/api/mobile/v1/pairings':
                return self._json(201, _mobile_pairings.begin(body, addr, origin))
            if path == '/api/mobile/v1/code/start':
                self._usage_context.update(action='mobile_code_start')
                return self._json(201, _mobile_pairings.start_code(body, addr, origin))
            if path == '/api/mobile/v1/code/status':
                self._usage_context.update(action='mobile_code_status')
                return self._json(200, _mobile_pairings.code_status(body, addr, origin))
            if path == '/api/mobile/v1/invitations/claim':
                self._usage_context.update(action='mobile_invite_claim')
                return self._json(201, _mobile_pairings.claim(body, addr, origin))
            if path == '/api/mobile/v1/exchange':
                actor, credential, scope = _mobile_pairings.exchange(body, addr, origin)
                if not credential.startswith('passkey:') or not passkey_store().active(credential[8:], actor):
                    return self._json(403, {'error': 'The approving passkey is no longer active.'})
                sid, csrf = create_session(addr, actor, credential, mobile=True, mobile_scope=scope)
                self._usage_context.update(actor=actor, action='mobile_pair', session=hashlib.sha256(sid.encode()).hexdigest()[:16])
                return self._json(200, {'ok': True, 'csrf': csrf, 'actor': actor,
                                       'scope': scope, 'idle_timeout_seconds': SESSION_TTL},
                    {'Set-Cookie': 'rdpwc_session=%s; HttpOnly; SameSite=Strict; Path=/; Secure' % sid})
            sid, sess = self._session()
            if not sess:
                return self._json(401, {'error': 'Sign in with your approved passkey.'})
            if sess.get('actor') != 'owner' or (sess.get('mobile') and not (
                    sess.get('mobile_scope') == 'administration' and path == '/api/mobile/v1/revoke')):
                return self._json(403, {'error': 'Owner browser session required.'})
            if not hmac.compare_digest(self.headers.get('X-CSRF-Token', '').encode(), sess['csrf'].encode()):
                return self._json(403, {'error': 'CSRF check failed.'})
            if path == '/api/mobile/v1/code/approve':
                self._usage_context.update(actor=sess['actor'], action='mobile_code_approve')
                return self._json(200, _mobile_pairings.approve_code(
                    body, origin, sess['actor'], sess['credential_hash']))
            if path == '/api/mobile/v1/invitations':
                self._usage_context.update(actor=sess['actor'], action='mobile_invite')
                invite = _mobile_pairings.invite(addr, sess['actor'], sess['credential_hash'])
                if validated_url(STATE) == origin + '/':
                    invite.update(invitation_handoff(invite, origin.removeprefix('https://')))
                return self._json(201, invite)
            self._usage_context.update(actor=sess['actor'], action='mobile_consent')
            if path == '/api/mobile/v1/consent':
                if type(body.get('approve')) is not bool:
                    return self._json(400, {'error': 'Choose Approve or Deny.'})
                return self._json(200, _mobile_pairings.consent(str(body.get('request', '')), addr, origin,
                    sess['actor'], sess['credential_hash'], body['approve']))
            if path == '/api/mobile/v1/revoke':
                with _session_lock:
                    for key, row in list(_sessions.items()):
                        if (row.get('mobile') and row.get('credential_hash') == sess.get('credential_hash')
                                and hmac.compare_digest(hashlib.sha256(key.encode()).hexdigest()[:24], str(body.get('id', '')))):
                            del _sessions[key]
                            return self._json(200, {'ok': True})
                return self._json(404, {'error': 'App session not found.'})
            return self._json(404, {'error': 'Unknown mobile operation.'})
        except PairingError as exc:
            return self._json(exc.status, {'error': str(exc)})
        except Exception:
            return self._json(503, {'error': 'App sign-in service unavailable. Retry later.'})

    def _body(self):
        if self.headers.get("Transfer-Encoding"):
            self.close_connection = True
            raise ValueError("transfer encoding is not supported")
        try:
            n = int(self.headers.get("Content-Length", 0) or 0)
        except ValueError:
            self.close_connection = True
            raise ValueError("invalid content length")
        if n < 0 or n > MAX_BODY:
            self.close_connection = True
            raise OverflowError("request body too large")
        raw = self.rfile.read(n)
        if len(raw) != n:
            self.close_connection = True
            raise ValueError("incomplete request body")
        body = json.loads(raw.decode("utf-8")) if n else {}
        if not isinstance(body, dict):
            raise ValueError("JSON object required")
        return body

    def _files_body(self, limit):
        lengths = self.headers.get_all("Content-Length", [])
        if (self.headers.get_all("Transfer-Encoding") or len(lengths) != 1
                or not re.fullmatch(r"[0-9]{1,10}", lengths[0])):
            raise mobile_files.FilesError(400, "A fixed Content-Length is required.")
        size = int(lengths[0])
        if size > limit:
            raise mobile_files.FilesError(413, "Request body is too large.")
        deadline = time.monotonic() + 15
        body = bytearray()
        try:
            while len(body) < size:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise TimeoutError()
                self.connection.settimeout(remaining)
                chunk = self.rfile.read1(size - len(body))
                if not chunk:
                    raise mobile_files.FilesError(400, "Incomplete request body.")
                body.extend(chunk)
        except TimeoutError:
            raise mobile_files.FilesError(408, "Request body timed out.") from None
        finally:
            self.connection.settimeout(15)
        return body

    def _files_send_download(self, download):
        with download as (stream, size, etag):
            matches = self.headers.get_all("If-Match", [])
            precondition = ",".join(matches)
            if matches and precondition.strip() != "*" and etag not in (
                    tag.strip() for tag in precondition.split(",")):
                return self._json(412, {"error": "The file has changed."})
            ranges = self.headers.get_all("Range", [])
            offset, status = 0, 200
            if ranges:
                match = re.fullmatch(r"bytes=([0-9]{1,20})-", ranges[0]) if len(ranges) == 1 else None
                if match is None or int(match[1]) >= size:
                    return self._json(416, {"error": "Range not satisfiable."},
                                      {"Content-Range": f"bytes */{size}"})
                offset, status = int(match[1]), 206
            stream.seek(offset)
            remaining = size - offset
            self.send_response(status)
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Content-Disposition", "attachment")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("ETag", etag)
            self.send_header("Content-Length", str(remaining))
            if status == 206:
                self.send_header("Content-Range", f"bytes {offset}-{size - 1}/{size}")
            self._security_headers()
            try:
                self.end_headers()
                while remaining:
                    data = stream.read(min(remaining, mobile_files.CHUNK_BYTES))
                    if not data:
                        self.close_connection = True
                        break
                    self.wfile.write(data)
                    remaining -= len(data)
            except OSError:
                self.close_connection = True

    def _files_request(self, url):
        self._usage_context = None
        mutation = self.command in ("POST", "PUT")
        was_closing = self.close_connection
        if mutation or self.headers.get_all("Transfer-Encoding") or self.headers.get_all("Content-Length"):
            self.close_connection = True
        try:
            proxy = self._proxy_context()
            if (STATE.get("mobile_files_enabled") is not True or not passkey_mode()
                    or STATE.get("mobile_test_runner") is True or STATE.get("passkey_local_test") is True
                    or proxy is None or proxy.origin != STATE.get("passkey_origin")):
                raise mobile_files.FilesError(404, mobile_files.UNAVAILABLE)
            if not self._host_ok() or not client_allowed(self.client_address[0]):
                raise mobile_files.FilesError(403, mobile_files.UNAVAILABLE)
            if mutation and self.headers.get_all("Origin", []) != [proxy.origin]:
                raise mobile_files.FilesError(403, "Request origin rejected.")
            sid, session = self._session()
            if not session:
                raise mobile_files.FilesError(401, "Approved passkey session required.")
            can_upload = mobile_files.access(session, STATE.get("mobile_files_monitoring_read") is True)
            route = url.path.removeprefix(mobile_files.PREFIX)
            upload_id = route.removeprefix("uploads/") if route.startswith("uploads/") else None
            if (mutation or upload_id is not None) and not can_upload:
                raise mobile_files.FilesError(403, "Owner administration required for uploads.")
            if mutation:
                csrf = self.headers.get_all("X-CSRF-Token", [])
                if len(csrf) != 1 or not hmac.compare_digest(csrf[0].encode(), session["csrf"].encode()):
                    raise mobile_files.FilesError(403, "CSRF check failed.")
            if self.command == "GET":
                if route == "roots":
                    return self._json(200, _mobile_files.roots(can_upload))
                if route in ("list", "download"):
                    try:
                        query = parse_qs(url.query, keep_blank_values=True, strict_parsing=True,
                                         errors="strict", max_num_fields=3)
                        if any(len(values) != 1 for values in query.values()):
                            raise ValueError()
                    except ValueError:
                        raise mobile_files.FilesError(400, "Invalid file query.") from None
                    root = query.get("root", [None])[0]
                    path = query.get("path", [""])[0]
                    if route == "list":
                        return self._json(200, _mobile_files.listing(root, path, query.get("cursor", [None])[0]))
                    return self._files_send_download(_mobile_files.download(root, path))
                if upload_id is not None:
                    return self._json(200, _mobile_files.status(sid, upload_id))
            if (self.command == "POST" and route == "uploads") or (
                    self.command == "PUT" and upload_id is not None):
                offset = self.headers.get_all("X-RDP-Offset", [])
                if self.command == "PUT" and (len(offset) != 1 or not re.fullmatch(r"[0-9]{1,18}", offset[0])):
                    raise mobile_files.FilesError(400, "A decimal upload offset is required.")
                body = self._files_body(MAX_BODY if self.command == "POST" else mobile_files.CHUNK_BYTES)
                self.close_connection = was_closing
                if self._session()[0] != sid:
                    raise mobile_files.FilesError(401, "Approved passkey session required.")
                if self.command == "POST":
                    try:
                        body = json.loads(body.decode("utf-8"))
                        if not isinstance(body, dict):
                            raise ValueError()
                    except (ValueError, RecursionError):
                        raise mobile_files.FilesError(400, "Invalid upload JSON.") from None
                    return self._json(201, _mobile_files.start(sid, body))
                return self._json(200, _mobile_files.append(sid, upload_id, int(offset[0]), body))
            raise mobile_files.FilesError(404, mobile_files.UNAVAILABLE)
        except mobile_files.FilesError as exc:
            return self._json(exc.status, {"error": str(exc)})
        except (BrokenPipeError, ConnectionResetError, TimeoutError):
            self.close_connection = True
        except OSError:
            return self._json(503, {"error": mobile_files.UNAVAILABLE})

    def do_PUT(self):
        url = urlparse(self.path)
        if url.path.startswith(mobile_files.PREFIX):
            return self._files_request(url)
        self.close_connection = True
        self._usage_context = None
        return self._json(404, {"error": "not found"})

    def do_GET(self):
        self._usage_context = None
        u = urlparse(self.path)
        if u.path.startswith(mobile_files.PREFIX):
            return self._files_request(u)
        if not self._host_ok(): return self._json(421, {"error": "invalid Host header"})
        if not client_allowed(self.client_address[0]):
            return self._json(403, {"error": "client IP not allowed"})
        if (u.path in ('/mobile/authorize', '/mobile/pair-phone')
                or u.path.startswith('/api/mobile/v1/')):
            return self._mobile_get(u.path, u.query)
        if u.path in ("/", "/index.html"):
            qs = parse_qs(u.query)
            otp = (qs.get("otp") or [""])[0]
            exp = (qs.get("exp") or [""])[0]
            if not passkey_mode() and otp and exp and verify_otp(otp, exp):
                # One-time auto-login: set the session cookie and drop the params.
                sid, _csrf = create_session(self._client_identity())
                self.send_response(302)
                secure = "; Secure" if self._secure_request() else ""
                self.send_header("Set-Cookie",
                                 "rdpwc_session=%s; HttpOnly; SameSite=Strict; Path=/%s"
                                 % (sid, secure))
                self.send_header("Location", "/")
                self.send_header("Content-Length", "0")
                self.send_header("Cache-Control", "no-store")
                self._security_headers(); self.end_headers()
                return
            try:
                with open(HTML_PATH, "rb") as f: body = f.read()
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Cache-Control", "no-store")
                self._security_headers()
                self.end_headers(); self.wfile.write(body)
            except OSError as e:
                self._json(500, {"error": "UI file missing: %r" % e})
            return
        if u.path == "/assets/night_signal.css":
            try:
                with open(os.path.join(BASE_DIR, "night_signal.css"), "rb") as stream:
                    body = stream.read()
                self.send_response(200)
                self.send_header("Content-Type", "text/css; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Cache-Control", "no-store")
                self._security_headers()
                self.end_headers(); self.wfile.write(body)
            except OSError:
                self._json(404, {"error": "Panel stylesheet unavailable"})
            return
        if u.path in ("/assets/setup.js", "/assets/passkeys.js"):
            try:
                with open(os.path.join(BASE_DIR, u.path.rsplit("/", 1)[1]), "rb") as stream:
                    body = stream.read()
                self.send_response(200)
                self.send_header("Content-Type", "application/javascript; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Cache-Control", "no-store")
                self._security_headers()
                self.end_headers(); self.wfile.write(body)
            except OSError:
                self._json(404, {"error": "Setup script unavailable"})
            return
        if u.path == "/health":
            if passkey_mode():
                try:
                    passkey_store()
                except Exception:
                    return self._json(503, {"ok": False, "auth": "passkey"})
            mobile_pairing = self._mobile_enabled()
            payload = {"ok": True, "ts": time.time(),
                                    "auth": "passkey" if passkey_mode() else "token",
                                    "mobile_pairing_supported": passkey_mode(),
                                    "mobile_pairing": mobile_pairing, "mobile_code_pairing": mobile_pairing}
            if not mobile_pairing:
                payload["mobile_pairing_hint"] = MOBILE_PAIRING_HINT
            return self._json(200, payload)
        if u.path == "/api/auth/config":
            return self._json(200, {"mode": "passkey" if passkey_mode() else "token",
                                    "test_mode": STATE.get('mobile_test_runner') is True})
        if u.path == "/api/session":
            _sid, sess = self._session()
            return self._json(200 if sess else 401,
                              {"ok": bool(sess), "csrf": sess.get("csrf") if sess else "",
                               "actor": sess.get("actor", "") if sess else "",
                               "idle_timeout_seconds": SESSION_TTL})
        _sid, active_session = self._session()
        if not active_session: return self._json(401, {"error": "authentication required"})
        mobile_paths = MANAGE_PATHS if active_session.get('mobile_scope') == 'administration' else READ_PATHS
        if active_session.get('mobile') and u.path not in mobile_paths:
            return self._json(403, {'error': 'This app session has monitoring access only.'})
        if u.path == "/api/stats":
            global _last_stats_read
            _last_stats_read = time.monotonic()
        if u.path == "/api/stats" and (parse_qs(u.query).get("view") or [""])[0] == "alert-status":
            try:
                with _lock:
                    sample = dict(LIVE)
                status = alert_status_projection(sample)
            except (ValueError, TypeError, OverflowError):
                return self._json(503, {"error": "Alert status unavailable."})
            return self._json(200, status)
        if u.path == "/api/stats":
            with _lock:
                s = dict(LIVE)
                s["live_history"] = list(LIVE_RESOURCES)
            s["network"] = network_snapshot()
            s["disk_policy"] = disk_threshold_policy()
            now = time.time()
            ts = s.get("ts")
            s["sample_age"] = max(0.0, now - ts) if ts else None
            s["stale"] = s["sample_age"] is None or s["sample_age"] > SAMPLE_STALE_AFTER
            s["err"] = LAST_ERR
            return self._json(200, s)
        if u.path == "/api/network":
            try:
                since = float((parse_qs(u.query).get("since") or [0])[0])
            except ValueError:
                since = 0
            return self._json(200, {"ts": time.time(), "network": network_snapshot(since=since if since > 0 else None)})
        if u.path == "/api/disk/usage":
            path = (parse_qs(u.query).get("path") or [""])[0]
            try:
                return self._json(200, disk_usage_report(path))
            except DiskUsageError as exc:
                return self._json(400, {"error": str(exc)})
            except Exception:
                return self._json(503, {"error": "The disk folder scan could not be completed."})
        if u.path == "/api/disk/processes":
            try:
                return self._json(200, disk_process_working_dirs())
            except RuntimeError as exc:
                return self._json(503, {"error": str(exc)})
        if u.path == "/api/apps/icon":
            try:
                app = app_from_query(u.query)
            except ValueError:
                return self._json(400, {"error": "Invalid app name."})
            with _lock:
                pids = next((row.get("pids", ()) for row in LIVE.get("apps", ()) if row.get("app") == app), ())
            try:
                icon = get_icon(app, pids)
            except Exception:
                icon = None
            return self._json(200, {"icon": icon})
        if u.path == "/api/apps/history":
            try:
                app = app_from_query(u.query)
            except ValueError:
                return self._json(400, {"error": "Invalid app name."})
            try:
                points = APP_HISTORY.points(app)
            except (OSError, SQLiteError):
                return self._json(503, {"error": "App history unavailable."})
            return self._json(200, {"points": points})
        if u.path == "/api/bandwidth/usage":
            ok, out = panel_request("traffic_get", timeout=10)
            return self._json(200 if ok else 503, out if isinstance(out, dict) else {"error": out})
        if u.path == "/api/bandwidth/connections":
            try:
                return self._json(200, bandwidth_connections())
            except Exception:
                return self._json(503, {"error": "Could not read network connections. Retry; elevated access may be required."})
        if u.path == "/api/history":
            return self._json(200, {"points": HIST.tail(1500), "rdpmon": rdpm_history()[-1500:]})
        if u.path == "/api/security":
            cfg = {k: v for k, v in rdpm_config().items()
                   if not any(x in k.lower() for x in ("token", "secret", "password",
                                                       "passphrase", "key", "auth",
                                                       "credential", "private"))}
            return self._json(200, {"config": cfg, "blocked": rdpm_blocked(),
                                    "traffic": rdpm_traffic(), "sessions": rdp_sessions(),
                                    "rdp_ips": LIVE.get("rdp_ips", [])})
        if u.path == "/api/proc":
            pid = (parse_qs(u.query).get("pid") or ["0"])[0]
            try: return self._json(200, act_proc_detail(pid))
            except Exception as e: return self._json(500, {"error": repr(e)})
        if u.path == "/api/sysinfo": return self._json(200, act_sysinfo())
        if u.path == "/api/netstat": return self._json(200, {"items": act_netstat()})
        if u.path == "/api/services":
            try:
                return self._json(200, {"items": act_list_services()})
            except RuntimeError as exc:
                return self._json(503, {"error": str(exc)})
        if u.path == "/api/backup": return self._json(200, backup_info())
        if u.path == "/api/suite-update":
            _sid, session = self._session()
            if session.get("actor") != "owner":
                return self._json(403, {"error": "Suite updates require the owner login."})
            ok, out = panel_request("suite_update_get", timeout=10)
            return self._json(200 if ok else 503, out if ok else {"error": out})
        if u.path in ("/api/setup", "/api/setup/jobs", "/api/setup/browse"):
            _sid, session = self._session()
            if session.get("actor") != "owner":
                return self._json(403, {"error": "Setup requires the owner login."})
            if u.path.endswith("/browse"):
                params = parse_qs(u.query)
                ok, out = panel_request("setup_browse", {"path": (params.get("path") or [""])[0][:1000],
                                                         "offset": (params.get("offset") or [0])[0]}, timeout=15)
            else:
                ok, out = panel_request("setup_jobs" if u.path.endswith("/jobs") else "setup_get", timeout=30)
            payload = ({"jobs": out} if u.path.endswith("/jobs") else out) if ok else {"error": out}
            return self._json(200 if ok else 503, payload)
        if u.path == "/api/docs":
            try:
                with open(os.path.join(RDPDIR, "docs", "COMMANDS.md"),
                          encoding="utf-8", errors="replace") as f:
                    return self._json(200, {"markdown": f.read()})
            except OSError:
                return self._json(404, {"error": "documentation is not generated yet"})
        if u.path == "/api/rdp":
            ok, out = panel_request("rdp_status", timeout=10)
            return self._json(200 if ok else 503, out if isinstance(out, dict) else {"error": out})
        if u.path == "/api/settings":
            ok, out = panel_request("settings_get", timeout=15)
            if ok and isinstance(out, dict):
                out["execution"] = execution_permissions()
                out.setdefault("groups", []).append({"name": "Panel access", "items": [
                    {"key": "panelexec", "label": "Panel command execution", "type": "bool",
                     "value": bool(EXEC_ENABLED)}]})
            return self._json(200 if ok else 503, out if isinstance(out, dict) else {"error": out})
        if u.path == "/api/traps":
            ok, out = panel_request("trap", {"op": "list"}, timeout=10)
            return self._json(200 if ok else 503, {"items": out} if ok else {"error": out})
        if u.path == "/api/automation":
            which = (parse_qs(u.query).get("list") or [""])[0]
            ok, out = panel_request("automation", {"list": which, "op": "list"}, timeout=10)
            return self._json(200 if ok else 503, {"items": out} if ok else {"error": out})
        if u.path == "/api/users":
            ok, out = panel_request("users_list", timeout=20)
            return self._json(200 if ok else 503,
                              {"items": out} if ok else {"error": out})
        if u.path == "/api/diag":
            qs = parse_qs(u.query)
            op = (qs.get("op") or [""])[0]
            arg = (qs.get("arg") or [""])[0]
            if op not in ("diagnose", "logstats", "logs", "firewall", "netstat",
                          "when", "ps", "bigfiles", "temp", "startup", "updates",
                          "sysinfo", "harden", "report", "logins", "botlog",
                          "configbackup", "dumps", "speedtest", "nettest"):
                return self._json(400, {"error": "invalid diagnostic"})
            ok, out = panel_request("diag", {"op": op, "arg": arg[:64]}, timeout=150)
            return self._json(200 if ok else 503, {"text": out} if ok else {"error": out})
        if u.path == "/api/search":
            try:
                params = parse_qs(u.query, max_num_fields=3)
            except ValueError:
                return self._json(400, {"error": "Invalid search query."})
            term = clean_search_term((params.get("q") or [""])[0])
            if len(term) < SEARCH_MIN_CHARS:
                return self._json(400, {"error": "Enter at least %d characters to search." % SEARCH_MIN_CHARS})
            try:
                return self._json(200, search_snapshot(term, active_session))
            except Exception:
                return self._json(503, {"error": "Search could not be completed. Try again."})
        if u.path == "/api/audit":
            try:
                with open(AUDIT_FILE, encoding="utf-8") as f:
                    lines = collections.deque(f, maxlen=200)
                    items = [json.loads(x) for x in lines if x.strip()]
                return self._json(200, {"items": items})
            except FileNotFoundError: return self._json(200, {"items": []})
        if u.path == "/api/usage":
            return self._json(200, summarize(read_events(USAGE_FILE)))
        if u.path == "/api/file":
            if not DOWNLOADS_ENABLED:
                return self._json(403, {"error": "file downloads are disabled"})
            fp = (parse_qs(u.query).get("path") or [""])[0]
            fp = os.path.realpath(fp)
            roots = [os.path.realpath(os.path.expandvars(x))
                     for x in STATE.get("download_roots", [])]
            if not path_in_roots(fp, roots):
                return self._json(403, {"error": "path outside approved roots"})
            if not os.path.isfile(fp): return self._json(404, {"error": "not a file"})
            size = os.path.getsize(fp)
            if size > MAX_DOWNLOAD:
                return self._json(413, {"error": "file exceeds 50 MB limit"})
            audit("download", fp)
            # Once the response headers are sent we cannot emit a second status
            # line. On a mid-stream error just close the connection.
            try:
                handle = open(fp, "rb")
            except OSError as e:
                return self._json(500, {"error": repr(e)})
            self.send_response(200)
            self.send_header("Content-Type", "application/octet-stream")
            safe_name = os.path.basename(fp).replace('"', "_")
            self.send_header("Content-Disposition", "attachment; filename=\"%s\"" % safe_name)
            self.send_header("Content-Length", str(size))
            self._security_headers(); self.end_headers()
            try:
                with handle:
                    while True:
                        chunk = handle.read(64 * 1024)
                        if not chunk: break
                        self.wfile.write(chunk)
            except OSError:
                self.close_connection = True
            return
        return self._json(404, {"error": "not found"})

    def _login_success(self, actor, credential_hash):
        addr = self._client_identity()
        login_clear_failures(addr)
        sid, csrf = create_session(addr, actor, credential_hash)
        self._usage_context["actor"] = actor
        self._usage_context["session"] = hashlib.sha256(sid.encode()).hexdigest()[:16]
        secure = "; Secure" if self._secure_request() else ""
        return self._json(200, {"ok": True, "csrf": csrf, "actor": actor,
                               "idle_timeout_seconds": SESSION_TTL},
                          {"Set-Cookie": "rdpwc_session=%s; HttpOnly; SameSite=Strict; Path=/%s" % (sid, secure)})

    def _passkey_request(self, path, body):
        if not passkey_mode():
            return self._json(404, {"error": "Passkey sign-in is not enabled."})
        origin = STATE.get("passkey_origin", "")
        local_test = (STATE.get("passkey_local_test") is True and BIND == "127.0.0.1"
                      and origin == "http://localhost:%s" % self.server.server_address[1]
                      and self.headers.get("Host") == "localhost:%s" % self.server.server_address[1])
        if self.headers.get("Origin") != origin or not (self._secure_request() or local_test):
            return self._json(403, {"error": "Passkey origin or secure transport rejected."})
        addr = self._client_identity()
        if login_rate_limited(addr):
            return self._json(429, {"error": "Too many sign-in attempts. Retry later."})
        parts = path.split("/")
        if len(parts) != 5 or parts[3] not in ("login", "register") or parts[4] not in ("begin", "complete"):
            return self._json(404, {"error": "Unknown passkey operation."})
        kind, phase = parts[3:]
        from passkey_auth import PasskeyError
        try:
            store = passkey_store()
            if phase == "begin":
                options, nonce = store.begin(kind, addr)
                secure = "; Secure" if self._secure_request() else ""
                return self._json(200, options, {"Set-Cookie":
                    "rdpwc_webauthn=%s; HttpOnly; SameSite=Strict; Path=/api/auth; Max-Age=120%s" % (nonce, secure)})
            try:
                nonce = SimpleCookie(self.headers.get("Cookie", ""))["rdpwc_webauthn"].value
            except Exception:
                raise PasskeyError("Start the passkey request again.") from None
            result = store.complete(kind, nonce, addr, body.get("credential", {}), body.get("label", "My device"))
            if kind == "login":
                return self._login_success(result["actor"], result["credential_hash"])
            return self._json(200, result)
        except PasskeyError as exc:
            login_record_failure(addr)
            return self._json(400, {"error": str(exc)})
        except Exception:
            return self._json(503, {"error": "Passkey service unavailable. Ask the local administrator to check TEST configuration."})

    def do_POST(self):
        u = urlparse(self.path)
        if u.path.startswith(mobile_files.PREFIX):
            return self._files_request(u)
        self._usage_context = {"action": "login" if u.path == "/api/login" else "request",
                               "actor": "unauthenticated", "request_id": secrets.token_hex(16),
                               "started": time.monotonic()}
        if not self._host_ok():
            self.close_connection = True
            return self._json(421, {"error": "invalid Host header"})
        if not client_allowed(self.client_address[0]):
            return self._json(403, {"error": "client IP not allowed"})
        try:
            body = self._body()
        except OverflowError:
            return self._json(413, {"error": "request body too large"})
        except Exception:
            return self._json(400, {"error": "invalid JSON"})
        if u.path.startswith('/api/mobile/v1/'):
            return self._mobile_post(u.path, body)
        if u.path.startswith("/api/auth/"):
            return self._passkey_request(u.path, body)
        if u.path == "/api/login":
            if passkey_mode():
                return self._json(403, {"error": "Use a passkey to sign in."})
            addr = self._client_identity()
            if login_rate_limited(addr):
                return self._json(429, {"error": "too many login attempts"})
            actor, credential_hash = authenticate_login(body.get("token", ""))
            if actor is None:
                login_record_failure(addr)
                time.sleep(0.25)
                return self._json(401, {"error": "invalid token"})
            return self._login_success(actor, credential_hash)
        sid, sess = self._session()
        if not sess: return self._json(401, {"error": "authentication required"})
        if sess.get('mobile') and u.path != '/api/logout' and not (
                sess.get('mobile_scope') == 'administration' and sess.get('actor') == 'owner' and u.path == '/api/action'):
            return self._json(403, {'error': 'This app session has monitoring access only.'})
        self._usage_context["actor"] = sess.get("actor", "owner")
        self._usage_context["session"] = hashlib.sha256(sid.encode()).hexdigest()[:16]
        if not hmac.compare_digest(self.headers.get("X-CSRF-Token", "").encode("utf-8"),
                                   sess["csrf"].encode("utf-8")):
            return self._json(403, {"error": "CSRF check failed"})
        if u.path == "/api/logout":
            with _session_lock: _sessions.pop(sid, None)
            return self._json(200, {"ok": True})
        if u.path != "/api/action": return self._json(404, {"error": "not found"})
        act = str(body.get("action", ""))
        self._usage_context["action"] = audit_action(act, body)
        try:
            if act == "prepare":
                target = str(body.get("target", ""))
                if target not in CONFIRMED_ACTIONS:
                    return self._json(400, {"error": "invalid confirmation target"})
                try:
                    digest = action_confirmation_digest(target, body)
                except ValueError as exc:
                    return self._json(400, {"error": str(exc)})
                nonce = secrets.token_urlsafe(24)
                with _session_lock:
                    now = time.time()
                    sess["confirm"] = {k: v for k, v in sess["confirm"].items()
                                       if v["expires"] > now}
                    full = len(sess["confirm"]) >= 16
                    if not full:
                        sess["confirm"][nonce] = {"target": target, "expires": now + 60,
                                                  "digest": digest}
                if full:
                    return self._json(429, {"error": "too many pending confirmations"})
                return self._json(200, {"ok": True, "nonce": nonce})
            if requires_confirmation(act, body):
                try:
                    digest = action_confirmation_digest(act, body)
                except ValueError as exc:
                    return self._json(400, {"error": str(exc)})
                with _session_lock:
                    rec = sess["confirm"].pop(str(body.get("nonce", "")), None)
                if (not rec or rec["target"] != act or rec["expires"] < time.time()
                        or not hmac.compare_digest(rec.get("digest", ""), digest)):
                    return self._json(400, {"error": "fresh confirmation required"})
            if act == "suite_update":
                if sess.get("actor") != "owner":
                    return self._json(403, {"error": "Suite updates require the owner login."})
                args = {k: v for k, v in body.items() if k not in ("action", "nonce")}
                ok, out = panel_request("suite_update_action", args, timeout=20)
                return self._json(200, {"ok": ok, "out": out})
            if act in ("setup", "setup_token"):
                if passkey_mode() and (act == "setup_token" or body.get("op") == "remote"):
                    return self._json(403, {"error": "Use private Tailscale access and Passkey. Token disclosure and public access changes are disabled."})
                if sess.get("actor") != "owner":
                    return self._json(403, {"error": "Setup requires the owner login."})
                args = {k: v for k, v in body.items() if k not in ("action", "nonce")}
                ok, out = panel_request("setup_action" if act == "setup" else "setup_token", args, timeout=10)
                return self._json(200, {"ok": ok, "out": out})
            if act == "kill":
                n, errs = act_kill(body.get("pids", [])); return self._json(200, {"ok": n > 0, "killed": n, "errors": errs})
            if act == "kill_app":
                n, errs = act_kill(body.get("pids", [])); return self._json(200, {"ok": n > 0, "killed": n, "errors": errs})
            if act == "clean_temp":
                files, freed = act_clean_temp(); return self._json(200, {"ok": True, "files": files, "freed": freed})
            if act == "msg":
                act_msg(str(body.get("text", ""))[:300]); return self._json(200, {"ok": True})
            if act == "logoff":
                ok, out = act_logoff(body.get("sid", "")); return self._json(200, {"ok": ok, "out": out})
            if act == "service":
                ok, out = act_service(body.get("name", ""), body.get("mode", "status"))
                return self._json(200, {"ok": ok, "out": out})
            if act == "run_command":
                ok, out = act_run_command(str(body.get("cmd", ""))[:500], body.get("timeout", 30))
                return self._json(200, {"ok": ok, "out": out})
            if act == "start_program":
                ok, out = act_start_program(str(body.get("path", ""))[:300], str(body.get("args", ""))[:200])
                return self._json(200, {"ok": ok, "out": out})
            if act == "screenshot":
                fp, err = act_screenshot()
                if err: return self._json(500, {"error": err})
                with open(fp, "rb") as f: b64 = base64.b64encode(f.read()).decode()
                return self._json(200, {"ok": True, "png": "data:image/png;base64," + b64, "path": fp})
            if act == "backup_now":
                ok, out = act_backup_now(); return self._json(200, {"ok": ok, "out": out})
            if act == "backup_gui":
                ok, out = act_backup_gui(); return self._json(200, {"ok": ok, "out": out})
            if act == "restore":
                ok, out = act_restore(body.get("name", "")); return self._json(200, {"ok": ok, "out": out})
            if act == "drill":
                ok, out = act_drill(); return self._json(200, {"ok": ok, "out": out})
            if act == "user":
                try:
                    args = user_action_arguments(body)
                except ValueError as exc:
                    return self._json(400, {"error": str(exc)})
                ok, out = panel_request("user_action", args)
                audit("user", "%s %s -> %s" % (args["op"], args.get("name"), ok))
                return self._json(200, {"ok": ok, "out": out})
            if act == "rdp":
                op = str(body.get("op", ""))
                if op not in ("rdp_status", "rdp_allow_add", "rdp_allow_remove",
                              "rdp_allow_apply", "rdp_allow_clear", "lockdown", "panic"):
                    return self._json(400, {"error": "invalid operation"})
                args = {}
                if op in ("rdp_allow_add", "rdp_allow_remove"):
                    args["ip"] = str(body.get("ip", ""))[:64]
                if op in ("lockdown", "panic"):
                    args["mode"] = str(body.get("mode", "status"))[:16]
                ok, out = panel_request(op, args)
                audit("rdp", "%s %s -> %s" % (op, args, ok))
                return self._json(200, {"ok": ok, "out": out})
            if act == "settings_set":
                key = str(body.get("key", ""))[:32]
                value = str(body.get("value", ""))[:64]
                if key == "panelexec":
                    if value not in ("on", "off"):
                        return self._json(400, {"error": "Panel execution expects on or off"})
                    global EXEC_ENABLED
                    # Merge into the file as it is on disk: another process may have
                    # saved a setting (for example the app pairing toggle) since startup.
                    disk = load_json(STATE_FILE, {})
                    updated = dict(disk if isinstance(disk, dict) and disk else STATE, exec_enabled=(value == "on"))
                    if not harden_private_storage():
                        return self._json(500, {"error": "Could not protect panel settings"})
                    atomic_write(STATE_FILE, updated)
                    if not harden_file(STATE_FILE):
                        atomic_write(STATE_FILE, disk if isinstance(disk, dict) and disk else STATE)
                        return self._json(500, {"error": "Could not protect panel settings file"})
                    STATE.update(updated)
                    EXEC_ENABLED = updated["exec_enabled"]
                    audit("settings", "panelexec -> " + value)
                    return self._json(200, {"ok": True, "out": "Panel permission saved"})
                ok, out = panel_request("settings_set", {"key": key, "value": value,
                                                         "confirm": bool(body.get("confirm"))})
                audit("settings", "%s -> %s" % (key, ok))
                return self._json(200, {"ok": ok, "out": out})
            if act == "block_subnet":
                ok, out = panel_request("block_subnet",
                                        {"ip": str(body.get("ip", ""))[:64],
                                         "confirm": bool(body.get("confirm"))}, timeout=90)
                audit("block_subnet", "%s -> %s" % (body.get("ip"), ok))
                return self._json(200, {"ok": ok, "out": out})
            if act == "set_rdp_port":
                ok, out = panel_request("set_rdp_port",
                                        {"port": body.get("port"),
                                         "confirm": bool(body.get("confirm"))}, timeout=300)
                audit("set_rdp_port", "%s -> %s" % (body.get("port"), ok))
                return self._json(200, {"ok": ok, "out": out})
            if act == "mute":
                ok, out = panel_request("mute",
                                        {"minutes": body.get("minutes"),
                                         "off": bool(body.get("off"))}, timeout=10)
                audit("mute", "%s -> %s" % (body.get("minutes") or "off", ok))
                return self._json(200, {"ok": ok, "out": out})
            if act == "trap":
                ok, out = panel_request("trap",
                                        {"op": str(body.get("op", ""))[:12],
                                         "name": str(body.get("name", ""))[:40]}, timeout=10)
                audit("trap", "%s %s -> %s" % (body.get("op"), body.get("name"), ok))
                return self._json(200, {"ok": ok, "out": out})
            if act == "cancel_restart":
                ok, out = panel_request("cancel_restart", {}, timeout=20)
                audit("cancel_restart", "-> %s" % ok)
                return self._json(200, {"ok": ok, "out": out})
            if act == "automation":
                ok, out = panel_request("automation",
                                        {"list": str(body.get("list", ""))[:16],
                                         "op": str(body.get("op", ""))[:8],
                                         "name": str(body.get("name", ""))[:60],
                                         "ram_mb": body.get("ram_mb"),
                                         "run": str(body.get("run", ""))[:300]}, timeout=10)
                audit("automation", "%s %s %s -> %s"
                      % (body.get("list"), body.get("op"), body.get("name"), ok))
                return self._json(200, {"ok": ok, "out": out})
            if act == "test_alert":
                ok, out = panel_request("test_alert", {}, timeout=20)
                return self._json(200, {"ok": ok, "out": out})
            if act == "update_now":
                ok, out = panel_request("update_now",
                                        {"confirm": bool(body.get("confirm"))}, timeout=20)
                audit("update_now", "-> %s" % ok)
                return self._json(200, {"ok": ok, "out": out})
            if act == "exportlogs":
                ok, out = panel_request("exportlogs",
                                        {"scope": str(body.get("scope", "all"))[:16]}, timeout=20)
                audit("exportlogs", "%s -> %s" % (body.get("scope"), ok))
                return self._json(200, {"ok": ok, "out": out})
            if act == "send_file":
                ok, out = panel_request("send_file",
                                        {"path": str(body.get("path", ""))[:300]}, timeout=20)
                audit("send_file", "%s -> %s" % (body.get("path"), ok))
                return self._json(200, {"ok": ok, "out": out})
            if act == "block_ip":
                ok, out = block_ip(body.get("ip", "")); return self._json(200, {"ok": ok, "out": out})
            if act == "unblock_ip":
                ok, out = unblock_ip(body.get("ip", "")); return self._json(200, {"ok": ok, "out": out})
            if act in ("reboot", "shutdown"):
                return self._json(200, {"ok": act_reboot() if act == "reboot" else act_shutdown()})
            return self._json(400, {"error": "unknown action %r" % act})
        except Exception as e:
            return self._json(500, {"error": repr(e)})


# ---------------------------------------------------------------- main
def main():
    if sys.argv[1:2] and sys.argv[1] in ("private-enable", "pairing",
                                          "passkey-pending", "passkey-approve", "passkey-revoke"):
        try:
            from private_cli import execute
            return execute(sys.modules[__name__], sys.argv[1:])
        except (ValueError, OSError, ImportError) as exc:
            print("Private access setup failed:", str(exc))
            return 1
    if not passkey_mode():
        print("Configure private access locally first: private-enable https://HOST[:PORT]")
        return 1
    if passkey_mode() and sys.argv[1:2] and sys.argv[1] in (
            "token", "rotate-token", "operator-add", "remote-enable", "remote-disable",
            "remote-allow-add", "remote-allow-remove", "install-remote"):
        print("Use Tailscale Serve and the local passkey management commands.")
        return 1
    if sys.argv[1:2] and sys.argv[1] in ("operator-add", "operator-remove", "operator-list"):
        operation = sys.argv[1]
        records = STATE.setdefault("operators", {})
        if operation == "operator-list":
            print("\n".join(sorted(records)))
            return 0
        name = sys.argv[2] if len(sys.argv) == 3 else ""
        if not re.fullmatch(r"[A-Za-z0-9_.-]{1,40}", name) or name == "owner":
            print("Use operator-add NAME or operator-remove NAME (1-40 ASCII letters/digits/_.-).")
            return 1
        if operation == "operator-add":
            if name in records or len(records) >= 64:
                print("Operator already exists or the 64-operator limit was reached.")
                return 1
            token = secrets.token_urlsafe(32)
            records[name] = {"token_sha256": hashlib.sha256(token.encode()).hexdigest(), "created": time.time()}
        else:
            if name not in records:
                print("Operator not found.")
                return 1
            del records[name]
        atomic_write(STATE_FILE, STATE)
        if not harden_file(STATE_FILE):
            print("Operator state was saved, but its ACL could not be protected; no credential is displayed.")
            return 1
        if operation == "operator-add":
            print("Store this personal administrator token securely: " + token)
        else:
            print("Operator removed; their sessions are revoked on the next request.")
        return 0
    if "--install" in sys.argv or "install" in sys.argv[1:2]:
        return do_install(PORT, remote=False)
    if "install-remote" in sys.argv[1:2]:
        return do_install(PORT, remote=True)
    if "uninstall" in sys.argv[1:2]:
        return do_uninstall()
    if "url" in sys.argv[1:2]:
        if passkey_mode():
            from private_panel import validated_url
            print(validated_url(STATE) or "Private access is not configured")
            return 0
        scheme = "http" if BIND in ("127.0.0.1", "::1", "localhost") else "https"
        host = "127.0.0.1" if scheme == "http" else (external_ip() or "<SERVER_IP>")
        print("%s://%s:%d/" % (scheme, host, PORT)); return 0
    if "token" in sys.argv[1:2]:
        print(current_token()); return 0
    if "rotate-token" in sys.argv[1:2]:
        new_token = secrets.token_urlsafe(32)
        STATE["token_enc"] = dpapi_protect(new_token)
        atomic_write(STATE_FILE, STATE); harden_file(STATE_FILE)
        _token_cache["mtime"] = 0.0
        _token_cache["value"] = new_token
        with _session_lock: _sessions.clear()
        print("New login token (store securely): " + new_token)
        return 0
    if "remote-enable" in sys.argv[1:2]:
        extra = sys.argv[2:]
        allowed = None
        if "--allow" in extra:
            allowed = [x for x in extra[extra.index("--allow") + 1:] if x]
        return do_remote_enable(allowed)
    if "remote-disable" in sys.argv[1:2]:
        return do_remote_disable()
    if "remote-status" in sys.argv[1:2]:
        print(json.dumps(remote_status())); return 0
    if "remote-allow-add" in sys.argv[1:2]:
        return do_remote_allow(sys.argv[2:], add=True)
    if "remote-allow-remove" in sys.argv[1:2]:
        return do_remote_allow(sys.argv[2:], add=False)
    if not acquire_instance_lock():
        print("RDPWebConsole is already running for this installation.")
        return 1
    if passkey_mode():
        from private_panel import validated_url
        if BIND not in ("127.0.0.1", "::1", "localhost") or not validated_url(STATE):
            print("Refusing to start: Passkey mode requires loopback binding and an exact private HTTPS origin.")
            return 1
        try:
            passkey_store()
        except Exception:
            print("Refusing to start: verify private credential storage and install requirements-passkey.txt.")
            return 1
    if not harden_private_storage():
        print("Refusing to start: could not protect the WebConsole directory ACL.")
        return 1
    if not os.path.exists(HTML_PATH):
        open(HTML_PATH, "w", encoding="utf-8").write("<h1>RDPWebConsole</h1><p>UI file missing.</p>")
    threading.Thread(target=per_minute_job, daemon=True).start()
    def network_sampler():
        while True:
            network_sample_once(); time.sleep(1)
    threading.Thread(target=network_sampler, daemon=True).start()
    def sampler():
        psutil.cpu_percent(interval=None); psutil.cpu_percent(interval=None, percpu=True)
        time.sleep(0.5)
        while True:
            sample_once()
            # Stay within the app history measurement window even when idle.
            time.sleep(2 if time.monotonic() - _last_stats_read < 30 else 6)
    threading.Thread(target=sampler, daemon=True).start()
    try:
        cert, key = remote_security_config()
    except RuntimeError as e:
        print("Refusing to start: %s" % e)
        return 1
    srv = LimitedThreadingHTTPServer((BIND, PORT), Handler)
    srv.daemon_threads = True
    tls = BIND not in ("127.0.0.1", "::1", "localhost")
    if tls:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        ctx.load_cert_chain(cert, key)
        srv.tls_context = ctx
    disp = BIND if BIND in ("127.0.0.1", "localhost") else "[::1]" if BIND == "::1" else "<server-ip>"
    scheme = "https" if tls else "http"
    print("=" * 60)
    atomic_write(PID_FILE, os.getpid()); harden_file(PID_FILE)
    print(" RDPWebConsole v2 running")
    print(" console: %s://%s:%d/" % (scheme, disp, PORT))
    if BIND != "127.0.0.1":
        print(" remote access restricted by TLS + firewall/application IP allow-list")
    print(" bind=%s:%d | exec=%s" % (BIND, PORT, "on" if EXEC_ENABLED else "off"))
    print(" local autostart: python RDPWebConsole.py install")
    print("=" * 60)
    if BIND == "127.0.0.1" and IS_WIN and not passkey_mode():
        threading.Timer(1.0, lambda: webbrowser.open("http://127.0.0.1:%d/" % PORT)).start()
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        srv.server_close()
        _mobile_files.close()
        try: os.remove(PID_FILE)
        except OSError: pass
    return 0

if __name__ == "__main__":
    sys.exit(main() or 0)
