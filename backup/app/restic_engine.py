# -*- coding: utf-8 -*-
"""Incremental copy engine via restic — Uploads only variable parts, no duplicates, and always encrypted.

warehouse (repository) It could be:
    rclone:drive:VPS-Restic   ← Any destination rclone Pre-set (Google Drive, OneDrive, ...)
    D:\\restic-repo            ← A local folder or on another disk
    s3:..., b2:..., sftp:...  ← Other types restic

Restoration:  restic -r <repo> restore latest --target D:\\restore
"""

import os
import json
import shutil
import subprocess
import threading
import time
from collections import deque

from logger_utils import log as _default_log
from i18n import tr
import backup_engine
import cloud_uploader

RESTIC_DIR = os.path.join(backup_engine.TOOL_ROOT, "restic")
_NO_WINDOW = 0x08000000


def find_restic():
    exe = "restic.exe" if os.name == "nt" else "restic"
    local = os.path.join(RESTIC_DIR, exe)
    if os.path.exists(local):
        return local
    return shutil.which("restic")


def is_available():
    return find_restic() is not None


def _env(cfg):
    env = os.environ.copy()
    env["RESTIC_REPOSITORY"] = cfg["restic"].get("repository", "").strip()
    env["RESTIC_PASSWORD"] = cfg["restic"].get("password", "")
    path = cloud_uploader.config_path()
    if path:
        env["RCLONE_CONFIG"] = path
    else:
        env.pop("RCLONE_CONFIG", None)
    # restic On "rclone" Who PATH (Cucumber rclone.program Corrupts Windows paths)
    rclone = cloud_uploader.find_rclone()
    if rclone:
        env["PATH"] = os.path.dirname(os.path.abspath(rclone)) + os.pathsep + env.get("PATH", "")
    env.setdefault("RESTIC_CACHE_DIR", os.path.join(backup_engine.TOOL_ROOT, "restic", "cache"))
    return env


def _base(cfg):
    return [find_restic()]


def _launch_options():
    if os.name == "nt":
        return {"creationflags": _NO_WINDOW | subprocess.CREATE_NEW_PROCESS_GROUP}
    return {"start_new_session": True}


def _cancelled(cancel_event):
    return cancel_event is not None and cancel_event.is_set()


def _run(cfg, args, timeout=3600, cancel_event=None):
    try:
        cmd = _base(cfg) + args
        options = dict(env=_env(cfg), text=True, encoding="utf-8", errors="replace")
        if cancel_event is None:
            proc = subprocess.run(cmd, capture_output=True, timeout=timeout,
                                  creationflags=_NO_WINDOW if os.name == "nt" else 0, **options)
            stdout, stderr = proc.stdout, proc.stderr
        else:
            if _cancelled(cancel_event):
                return -1, "restic cancelled"
            proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                    **_launch_options(), **options)
            deadline = time.monotonic() + timeout
            while True:
                if _cancelled(cancel_event) or time.monotonic() >= deadline:
                    _terminate_tree(proc)
                    return -1, "restic cancelled" if _cancelled(cancel_event) else "restic timed out"
                try:
                    stdout, stderr = proc.communicate(timeout=0.2)
                    break
                except subprocess.TimeoutExpired:
                    continue
        return proc.returncode, ((stdout or "") + (stderr or "")).strip()
    except subprocess.TimeoutExpired:
        return -1, "restic timed out"
    except Exception as e:
        return -1, str(e)


def validate(cfg):
    """Returns an error message None."""
    if not is_available():
        return tr("core.restic.missing")
    if not cfg["restic"].get("repository", "").strip():
        return tr("core.restic.no_repo")
    if not cfg["restic"].get("password"):
        return tr("core.restic.no_password")
    return None


def ensure_repo(cfg, log, cancel_event=None):
    code, _out = _run(cfg, ["cat", "config"], timeout=300, cancel_event=cancel_event)
    if code == 0:
        return True
    if _cancelled(cancel_event):
        return False
    log(tr("core.restic.init"))
    code, out = _run(cfg, ["init"], timeout=600, cancel_event=cancel_event)
    if code != 0:
        log(tr("core.restic.init_failed", err=out[-500:]), "ERROR")
        return False
    return True


def _backup_args(cfg):
    bcfg = cfg["backup"]
    args = ["backup", "--json", "--exclude", backup_engine.TOOL_ROOT]
    if bcfg.get("use_vss") and os.name == "nt":
        args.append("--use-fs-snapshot")
    for ext in bcfg.get("exclude_extensions", []):
        ext = ext.strip()
        if ext:
            args += ["--iexclude", "*" + (ext if ext.startswith(".") else "." + ext)]
    for pat in backup_engine.normalize_patterns(bcfg.get("exclude_patterns", [])):
        args += ["--iexclude", pat]
    max_mb = int(bcfg.get("exclude_max_size_mb", 0) or 0)
    if max_mb > 0:
        args += ["--exclude-larger-than", f"{max_mb}M"]
    sources, missing = [], []
    for source in bcfg.get("sources", []):
        path = source.strip().strip('"')
        if not path:
            continue
        path = os.path.abspath(path)
        if not os.path.exists(path):
            missing.append(path)
        elif not backup_engine.is_inside_tool(path):
            sources.append(path)
    return args, sources, missing


def _terminate_tree(proc):
    """Kill restic and its children (for example the rclone helper process).

    Terminating only restic can leave rclone running and the repository locked.
    """
    if proc.poll() is not None:
        return
    try:
        if os.name == "nt":
            subprocess.run(["taskkill", "/F", "/T", "/PID", str(proc.pid)],
                           capture_output=True, creationflags=_NO_WINDOW, timeout=5)
        else:
            import signal
            os.killpg(os.getpgid(proc.pid), signal.SIGTERM)
    except Exception:
        pass
    try:
        proc.wait(timeout=2)
    except subprocess.TimeoutExpired:
        try:
            if os.name == "nt":
                proc.kill()
            else:
                os.killpg(proc.pid, signal.SIGKILL)
            proc.wait(timeout=2)
        except (OSError, subprocess.TimeoutExpired):
            pass


def run_backup(cfg, log=None, progress_cb=None, cancel_event=None):
    """He comes back dict: status ("ok"|"warn"|"cancelled"|"error"), summary, message."""
    _log = log or _default_log
    if _cancelled(cancel_event):
        return {"status": "cancelled"}
    err = validate(cfg)
    if err:
        _log(err, "ERROR")
        return {"status": "error", "message": err}
    args, sources, missing = _backup_args(cfg)
    if missing and cfg["backup"].get("require_all_sources", True):
        message = tr("core.backup.missing_sources", list=", ".join(missing[:5]))
        _log(message, "ERROR")
        return {"status": "error", "message": message, "missing": missing}
    if missing:
        _log("Missing backup sources: " + ", ".join(missing[:5]), "WARN")
    if not sources:
        return {"status": "error", "message": tr("core.backup.no_files"), "missing": missing}
    available = ensure_repo(cfg, _log, cancel_event=cancel_event)
    if _cancelled(cancel_event):
        return {"status": "cancelled"}
    if not available:
        return {"status": "error", "message": "repository init failed"}
    _log(tr("core.restic.start", repo=cfg["restic"]["repository"], count=len(sources)))

    try:
        proc = subprocess.Popen(_base(cfg) + args + sources, env=_env(cfg), stdout=subprocess.PIPE,
                                stderr=subprocess.PIPE, text=True, encoding="utf-8", errors="replace",
                                **_launch_options())
    except OSError as e:
        return {"status": "error", "message": str(e)}
    summary, errors, last_pct = None, [], -1
    stderr_lines = deque(maxlen=200)
    stderr_reader = threading.Thread(target=lambda: stderr_lines.extend(proc.stderr), daemon=True)
    stderr_reader.start()

    finished = threading.Event()

    def watch_cancellation():
        while not finished.wait(0.2):
            if cancel_event.is_set():
                _terminate_tree(proc)
                break

    if cancel_event is not None:
        threading.Thread(target=watch_cancellation, daemon=True).start()

    try:
        for line in proc.stdout:
            if _cancelled(cancel_event):
                break
            try:
                msg = json.loads(line)
            except ValueError:
                continue
            kind = msg.get("message_type")
            if kind == "status" and progress_cb:
                pct = int(float(msg.get("percent_done", 0)) * 90)
                if pct != last_pct:
                    last_pct = pct
                    progress_cb(pct, tr("core.restic.progress", percent=int(pct / 0.9)))
            elif kind == "error":
                item = msg.get("item") or ""
                e = (msg.get("error") or {}).get("message", "")
                errors.append(f"{item}: {e}")
                _log(tr("core.backup.compress_failed", path=item, err=e), "WARN")
            elif kind == "summary":
                summary = msg
        proc.wait()
    except Exception:
        _terminate_tree(proc)
        raise
    finally:
        finished.set()
    stderr_reader.join(timeout=5)

    if _cancelled(cancel_event):
        _log(tr("core.backup.cancelled"), "WARN")
        return {"status": "cancelled"}
    # 0 = success, 3 = Snapshot completed but some files could not be read
    if proc.returncode not in (0, 3) or not summary:
        tail = "".join(stderr_lines)[-500:]
        _log(tr("core.restic.failed", code=proc.returncode, err=tail), "ERROR")
        return {"status": "error", "message": tail}
    status = "ok" if proc.returncode == 0 and not missing else "warn"
    _log(tr("core.restic.done", snapshot=summary.get("snapshot_id", "")[:8],
            new=summary.get("files_new", 0), changed=summary.get("files_changed", 0),
            added_mb=f"{summary.get('data_added', 0) / 1024 / 1024:.1f}",
            total_mb=f"{summary.get('total_bytes_processed', 0) / 1024 / 1024:.1f}"))

    r = cfg["restic"]
    verified = None
    if r.get("check_after_backup", True) and cfg["backup"].get("verify", True):
        if progress_cb:
            progress_cb(96, tr("core.verify.running"))
        code, out = _run(cfg, ["check"], timeout=6 * 3600, cancel_event=cancel_event)
        if _cancelled(cancel_event):
            return {"status": "cancelled", "summary": summary, "errors": errors}
        verified = code == 0
        if verified:
            _log(tr("core.restic.check_ok"))
        else:
            _log(tr("core.restic.check_failed", err=out[-500:]), "ERROR")
            status = "error"
    if _cancelled(cancel_event):
        return {"status": "cancelled", "summary": summary, "errors": errors, "verified": verified}
    if status == "ok":
        if progress_cb:
            progress_cb(98, tr("core.restic.forget"))
        if _cancelled(cancel_event):
            return {"status": "cancelled", "summary": summary, "errors": errors, "verified": verified}
        code, out = _run(cfg, ["forget", "--prune",
                               "--keep-daily", str(int(r.get("keep_daily", 7))),
                               "--keep-weekly", str(int(r.get("keep_weekly", 4))),
                               "--keep-monthly", str(int(r.get("keep_monthly", 12)))],
                         timeout=6 * 3600, cancel_event=cancel_event)
        if _cancelled(cancel_event):
            return {"status": "cancelled", "summary": summary, "errors": errors, "verified": verified}
        if code != 0:
            _log(tr("core.restic.forget_failed", err=out[-300:]), "WARN")
            status = "warn"
    if progress_cb:
        progress_cb(100, tr("core.restic.finished"))
    return {"status": status, "summary": summary, "errors": errors, "verified": verified,
            "missing": missing}


def list_snapshots(cfg, limit=20):
    code, out = _run(cfg, ["snapshots", "--json"], timeout=300)
    if code != 0:
        return []
    try:
        snaps = json.JSONDecoder().raw_decode(out[out.find("["):])[0]
    except Exception:
        return []
    lines = [f"{s.get('short_id', '')}  {s.get('time', '')[:19].replace('T', ' ')}" for s in snaps]
    return lines[-limit:]


def latest_snapshot(cfg, cancel_event=None):
    """Return (snapshot, error) for the newest repository snapshot."""
    code, out = _run(cfg, ["snapshots", "--json"], timeout=300,
                     cancel_event=cancel_event)
    if code != 0:
        return None, "restic snapshots failed: " + out[-300:]
    try:
        start = out.find("[")
        if start < 0:
            raise ValueError("missing snapshot list")
        snaps = json.JSONDecoder().raw_decode(out[start:])[0]
        if not snaps:
            return None, "restic repository has no snapshots to drill"
        return max(snaps, key=lambda item: str(item.get("time", ""))), ""
    except Exception as exc:
        return None, "could not read restic snapshots: " + str(exc)[:200]


def restore_drill(cfg, target, log=None, cancel_event=None):
    """Restore the newest restic snapshot into an isolated directory and verify it.

    Drills must exercise the configured engine. Restoring a local ZIP while the
    backup engine is restic would report success for unrelated data.
    """
    _log = log or _default_log
    err = validate(cfg)
    if err:
        return {"status": "error", "message": err, "created": False}
    snapshot, err = latest_snapshot(cfg, cancel_event=cancel_event)
    if err:
        return {"status": "error", "message": err, "created": False}
    if _cancelled(cancel_event):
        return {"status": "cancelled", "message": "cancelled by user", "created": False}
    snapshot_id = str(snapshot.get("id") or snapshot.get("short_id") or "")
    if not snapshot_id:
        return {"status": "error", "message": "newest restic snapshot has no id", "created": False}
    short = str(snapshot.get("short_id") or snapshot_id[:8])
    _log(f"Restore drill: restoring restic snapshot {short} -> {target}")
    code, out = _run(cfg, ["restore", snapshot_id, "--target", target, "--verify"],
                     timeout=8 * 3600, cancel_event=cancel_event)
    if code != 0:
        return {"status": "error", "archive": short,
                "message": "restic restore failed: " + out[-500:], "created": True}
    return {"status": "ok", "archive": short, "dest": target, "created": True,
            "restored": 0, "checked": 0, "missing": [],
            "message": f"restored and verified restic snapshot {short}"}
