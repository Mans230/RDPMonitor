# -*- coding: utf-8 -*-
"""Backup mission coordinator + Daily scheduling + Automatic retry + Catch up on missed appointments.

    General contract (do not break it; the interface depends on it):
    run_full_backup(cfg, tg=None, manual=False, progress_cb=None, cancel_event=None) -> str
        Pass progress_cb(percent, message) And cancel_event (threading.Event) For the engine.
    run_with_retries(cfg, tg=None, manual=False, progress_cb=None, cancel_event=None) -> str

Case file logs/last_run.json Stores the last successful run + Summary — It is used to catch up
With the last back-up, be warned "There has been no successful backup since X An hour".
"""

import os
import json
import time
import socket
import threading
import datetime
import subprocess
from concurrent.futures import CancelledError, TimeoutError as FutureTimeout
from contextlib import ExitStack, contextmanager
from dataclasses import dataclass, field

from config_manager import CONFIG_LOCK, config_snapshot

from logger_utils import log, read_recent_logs
from i18n import tr
import backup_engine
import cloud_uploader
import monitor
from telegram_bot import FileDelivery

STATE_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "logs", "last_run.json")
RESULT_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "control", "last_result.json")


def _write_result(data):
    """Publish a structured result of the last job for the unified bot."""
    try:
        os.makedirs(os.path.dirname(RESULT_FILE), exist_ok=True)
        tmp = RESULT_FILE + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=True)
        os.replace(tmp, RESULT_FILE)
    except Exception:
        pass

# A global lock prevents two concurrent backups from running within a process (Scheduling + The bot + button)
_backup_lock = threading.Lock()
# Complete task lock (Pressure + Raise + Telegram) — A second request during playback is rejected instead of interference
_job_lock = threading.Lock()
_NO_WINDOW = 0x08000000


def is_busy():
    return _job_lock.locked()


_state_lock = threading.Lock()


def _load_state():
    try:
        with open(STATE_FILE, "r", encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return {}


def _write_state(state):
    """Write the state file atomically so a crash cannot leave it truncated."""
    os.makedirs(os.path.dirname(STATE_FILE), exist_ok=True)
    tmp = STATE_FILE + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(state, f)
    os.replace(tmp, STATE_FILE)


def record_successful_run(when=None, summary=""):
    """Store the time and summary of the last successful backup logs/last_run.json."""
    when = when or datetime.datetime.now()
    try:
        with _state_lock:
            state = _load_state()
            state.update({"last_success": when.isoformat(timespec="seconds"),
                          "last_attempt": when.isoformat(timespec="seconds"),
                          "summary": summary})
            _write_state(state)
    except Exception as e:
        log(tr("core.scheduler.state_save_failed", err=e), "WARN")


def last_successful_run():
    """He comes back datetime For the last successful run or None."""
    raw = _load_state().get("last_success")
    if not raw:
        return None
    try:
        return datetime.datetime.fromisoformat(raw)
    except (ValueError, TypeError):
        return None


def last_summary():
    return _load_state().get("summary", "")


def record_attempt(when=None):
    """Persist a scheduled attempt so a service restart does not repeat catch-up."""
    when = when or datetime.datetime.now()
    try:
        with _state_lock:
            state = _load_state()
            state["last_attempt"] = when.isoformat(timespec="seconds")
            _write_state(state)
    except Exception as e:
        log(tr("core.scheduler.state_save_failed", err=e), "WARN")


def last_attempted_run():
    raw = _load_state().get("last_attempt")
    try:
        return datetime.datetime.fromisoformat(raw) if raw else None
    except (ValueError, TypeError):
        return None


def _ago(when):
    if not when:
        return "never"
    hours = (datetime.datetime.now() - when).total_seconds() / 3600
    if hours < 1:
        return f"{int(hours * 60)} min ago"
    if hours < 48:
        return f"{hours:.1f} h ago"
    return f"{hours / 24:.1f} days ago"


def run_hook(cfg, which, status=""):
    """Run a pre command/After copying. He comes back True Upon success or failure of an order."""
    cmd = (cfg["backup"].get(f"{which}_command") or "").strip()
    if not cmd:
        return True
    timeout = max(1, int(cfg["backup"].get("hook_timeout_minutes", 60))) * 60
    env = os.environ.copy()
    env["BACKUP_STATUS"] = status
    env["BACKUP_TOOL_ROOT"] = backup_engine.TOOL_ROOT
    log(tr("core.hook.start", which=which, cmd=cmd))
    try:
        proc = subprocess.run(cmd, shell=True, capture_output=True, text=True, timeout=timeout,
                              env=env, encoding="utf-8", errors="replace",
                              creationflags=_NO_WINDOW if os.name == "nt" else 0)
        out = ((proc.stdout or "") + (proc.stderr or "")).strip()
        if out:
            log(tr("core.hook.output", which=which, out=out[-1500:]))
        if proc.returncode != 0:
            log(tr("core.hook.failed", which=which, code=proc.returncode), "ERROR")
            return False
        log(tr("core.hook.ok", which=which))
        return True
    except subprocess.TimeoutExpired:
        log(tr("core.hook.timeout", which=which, minutes=timeout // 60), "ERROR")
        return False
    except Exception as e:
        log(tr("core.hook.failed", which=which, code=e), "ERROR")
        return False


def _is_cancelled(cancel_event):
    return cancel_event is not None and cancel_event.is_set()


@dataclass
class _RetryBudget:
    remaining: int
    delay: int
    cancel_event: threading.Event | None
    attempt: int = 1

    def wait(self):
        if not self.remaining or _is_cancelled(self.cancel_event):
            return False
        self.remaining -= 1
        self.attempt += 1
        log(tr("core.scheduler.retry_wait", n=self.attempt, minutes=self.delay // 60))
        if self.cancel_event is not None:
            return not self.cancel_event.wait(self.delay)
        time.sleep(self.delay)
        return True


def _wait_for_delivery(future, timeout, cancel_event):
    deadline = time.monotonic() + max(0, timeout)
    while True:
        if _is_cancelled(cancel_event):
            future.cancel()
            return "unverified"
        remaining = deadline - time.monotonic()
        try:
            return "delivered" if future.result(timeout=min(0.2, max(0, remaining))) else "failed"
        except FutureTimeout:
            if future.done():
                return "failed"
            if remaining <= 0:
                # The server may have accepted the send before confirmation timed out.
                future.cancel()
                return "unverified"
        except CancelledError:
            return "unverified"
        except Exception:
            return "failed"


def _cloud_targets(cfg, remotes):
    return {**cfg, "cloud": {**cfg["cloud"], "remotes": remotes}}


@dataclass
class _ZipDelivery:
    cloud: dict[str, tuple[bool, str]] = field(default_factory=dict)
    links: dict[str, str] = field(default_factory=dict)
    telegram: str = "not enabled"
    telegram_link: bool = False
    notes: list[str] = field(default_factory=list)


def _deliver_zip(archive_path, cfg, tg, stats, size_mb, progress_cb, cancel_event, retry_budget):
    tcfg = cfg["telegram"]
    tg_enabled = tcfg.get("send_file", True) and tcfg.get("bot_enabled", True)
    tg_configured = all(tcfg.get(key) for key in ("bot_token", "api_id", "api_hash", "chat_id"))
    tg_active = tg_enabled and (tg_configured or bool(tg and tg.is_configured()))
    verify_tg = tcfg.get("verify_delivery", True)
    tg_timeout = int(tcfg.get("delivery_timeout", 3600))
    direct = size_mb <= float(tcfg.get("direct_max_mb", 45))
    remotes = list(dict.fromkeys(cloud_uploader._normalized_remotes(cfg)))
    allow_links = cfg["cloud"].get("allow_share_links", False)
    verify = cfg["backup"].get("verify", True)
    delivery = _ZipDelivery(telegram="failed" if tg_active else "not enabled")
    reset_delivery = getattr(tg, "reset_delivery", None)
    if tg_active and callable(reset_delivery):
        reset_delivery()
    link_remotes = set()
    file_delivery = FileDelivery()
    link_message = None
    telegram_method = None

    def cloud_progress(p, message):
        if progress_cb:
            progress_cb(95 + int(p * 4 / 100), message or "cloud upload")

    while not _is_cancelled(cancel_event):
        tg_needed = delivery.telegram == "failed"
        future = None
        if tg_needed and tg and direct and callable(getattr(tg, "queue_backup_file", None)):
            try:
                future = tg.queue_backup_file(archive_path, file_delivery)
            except Exception as e:
                log(tr("core.tg.send_failed", err=e), "ERROR")

        pending = [remote for remote in remotes if not delivery.cloud.get(remote, (False,))[0]]
        if pending:
            if cloud_uploader.is_available():
                try:
                    results = cloud_uploader.upload_to_cloud(
                        archive_path, _cloud_targets(cfg, pending), cloud_progress, verify=verify)
                except Exception as e:
                    log(f"Cloud delivery failed: {e}", "ERROR")
                    results = []
                outcomes = {remote: (ok, message) for remote, ok, message in results}
                for remote in pending:
                    delivery.cloud[remote] = outcomes.get(remote, (False, "no delivery result"))
            else:
                message = tr("core.scheduler.no_rclone")
                log(message, "ERROR")
                for remote in pending:
                    delivery.cloud[remote] = (False, message)

        delivered = [remote for remote, (ok, _) in delivery.cloud.items() if ok]
        if allow_links and delivered and not _is_cancelled(cancel_event):
            if stats.get("encrypted"):
                new_remotes = [remote for remote in delivered if remote not in link_remotes]
                if new_remotes:
                    link_remotes.update(new_remotes)
                    try:
                        links = cloud_uploader.get_share_link(archive_path, _cloud_targets(cfg, new_remotes))
                        delivery.links.update({remote: link for remote, link in (links or {}).items() if link})
                    except Exception as e:
                        log(f"Cloud share link creation failed: {e}", "WARN")
            elif not delivery.notes:
                delivery.notes.append(tr("core.scheduler.share_link_needs_encryption"))
                log(delivery.notes[-1], "WARN")

        if _is_cancelled(cancel_event):
            if future is not None:
                future.cancel()
            break
        if tg_needed and tg:
            if telegram_method is None:
                telegram_method = "link" if not direct and delivery.links else "file"
                if telegram_method == "link":
                    link_message = "\n".join(
                        [f"Large file ({size_mb:.1f} MB) - download link:"]
                        + [f"- {remote} {link}" for remote, link in delivery.links.items()])
                elif not direct:
                    tg.send_message(f"Uploading the file ({size_mb:.1f} MB) - it will arrive in a following message.")
            delivery.telegram_link = telegram_method == "link"
            delivery.telegram = _confirm_telegram(
                tg, archive_path, link_message, file_delivery, future, direct,
                verify_tg, tg_timeout, cancel_event)

        if (all(ok for ok, _ in delivery.cloud.values()) and delivery.telegram != "failed"
                or not retry_budget or not retry_budget.wait()):
            break
    return delivery


def _confirm_telegram(tg, path, link_message, file_delivery, future, direct,
                      verify, timeout, cancel_event):
    try:
        if link_message is not None:
            queue = getattr(tg, "queue_backup_message", None)
            if callable(queue):
                future = queue(link_message)
            else:
                return "unverified" if tg.send_message(link_message) else "failed"
        else:
            queue = getattr(tg, "queue_backup_file", None)
            if callable(queue):
                if not direct:
                    future = queue(path, file_delivery)
                if future is not None and not verify:
                    return "unverified"
            else:
                reset = getattr(tg, "reset_delivery", None)
                if callable(reset):
                    reset()
                if not tg.send_file(path):
                    return "failed"
                wait = getattr(tg, "wait_delivery", None)
                if not verify or not callable(wait):
                    return "unverified"
                delivered, failed = wait(timeout)
                return "delivered" if delivered and not failed else "failed"
        return _wait_for_delivery(future, timeout, cancel_event) if future is not None else "failed"
    except Exception as e:
        log(tr("core.tg.send_failed", err=e), "ERROR")
        return "failed"


def _zip_job(cfg, tg, kind_bot, started, progress_cb, cancel_event, retry_budget=None):
    """Return (status, report_text) — status: ok | partial | error | cancelled.

    "ok" requires every intended file to be captured, the archive to verify, and
    delivery to succeed on every configured destination. Anything less is
    "partial" and is never recorded as a successful backup.
    """
    # 1) pressure — Under the lock so that two pressures do not overlap (Timestamp collision/Resources)
    try:
        with _backup_lock:
            files, archive_status = backup_engine.create_backup(
                cfg, log, progress_cb=progress_cb, cancel_event=cancel_event)
    except Exception as e:
        log(tr("core.scheduler.archive_failed", err=e), "ERROR")
        return "error", f"Backup ({kind_bot}) failed during compression:\n{e}"

    if archive_status == "cancelled" or (not files and archive_status != "error"):
        return "cancelled", "Backup cancelled by user."
    if not files:
        log(tr("core.scheduler.archive_failed", err="create_backup returned status=error"), "ERROR")
        return "error", f"Backup ({kind_bot}) failed (archive creation or verification) — see the log on the VPS."

    archive_path = files[0]
    if not os.path.exists(archive_path):
        log(tr("core.scheduler.archive_vanished", name=os.path.basename(archive_path)), "ERROR")
        return "error", (f"Backup ({kind_bot}) failed — the archive disappeared from "
                         "local_backups before delivery (deleted while uploading?). See the log.")
    name = os.path.basename(archive_path)
    stats = backup_engine.LAST_STATS
    size = stats.get("size") or os.path.getsize(archive_path)
    count = stats.get("count", 0)
    size_mb = size / 1024 / 1024
    capture_incomplete = archive_status == "partial" or stats.get("vss") == "partial"
    backup_engine.mark_in_use(archive_path)
    try:
        delivery = _deliver_zip(archive_path, cfg, tg, stats, size_mb, progress_cb, cancel_event, retry_budget)
    finally:
        backup_engine.unmark_in_use(archive_path)
    if _is_cancelled(cancel_event):
        return "cancelled", "Backup cancelled by user."

    partial = (capture_incomplete or delivery.telegram in ("failed", "unverified")
               or any(not ok for ok, _ in delivery.cloud.values()))
    tcfg = cfg["telegram"]
    tg_active = delivery.telegram != "not enabled"
    tg_delivered = int(delivery.telegram == "delivered")
    tg_failed = int(delivery.telegram in ("failed", "unverified"))
    cloud_results = [(remote, ok, message) for remote, (ok, message) in delivery.cloud.items()]
    cloud_ok = [entry for entry in cloud_results if entry[1]]
    cloud_fail = [entry for entry in cloud_results if not entry[1]]
    cloud_configured = bool(cloud_results)
    share_links = delivery.links

    report_lines = [
        f"New backup ({kind_bot})",
        f"File: {name}",
        f"Size: {size_mb:.1f} MB | Files: {count}",
        f"Encryption: {'AES' if stats.get('encrypted') else 'none'}",
        f"VSS snapshot: {stats.get('vss', 'off')}",
    ]
    if stats.get("missing"):
        report_lines.append(f"Missing sources: {stats.get('missing')}")
    if stats.get("errors"):
        report_lines.append(f"Unreadable files: {stats.get('errors')}")
    report_lines.append("Archive test: "
                        + ("passed " if stats.get("verified") is True else "not verified"))
    tg_line = delivery.telegram
    if delivery.telegram == "delivered" and delivery.telegram_link:
        tg_line = "download link sent"
    elif delivery.telegram == "unverified":
        tg_line = "queued (unverified)"
    report_lines.append("Telegram: " + tg_line)
    report_lines.append(f"Cloud: {len(cloud_ok)} ok / {len(cloud_fail)} failed"
                        if cloud_configured else "Cloud: not enabled")
    if stats.get("sha256"):
        report_lines.append(f"#⃣ SHA-256: `{stats['sha256'][:16]}…`")
    report_lines += [f"{remote} {message}" for remote, _, message in cloud_fail]
    report_lines += [f"Note: {note}" for note in delivery.notes]
    report_lines += [f"Link: {remote} {link}" for remote, link in share_links.items()]
    report = "\n".join(report_lines)

    if tg and tg.is_configured() and tcfg.get("send_report", True):
        tg.send_message(report)

    if cloud_configured and cloud_results:
        cloud_msg = (f"Cloud delivery finished: {len(cloud_ok)} succeeded / {len(cloud_fail)} failed\n"
                     + "\n".join(f"   • {remote} {'' + msg if ok else '' + msg[:120]}"
                                 for remote, ok, msg in cloud_results))
        if tg and tg.is_configured() and tcfg.get("send_report", True):
            if getattr(tg, "temp_session", False):
                log(cloud_msg)
            else:
                tg.send_message(cloud_msg)
    summary = (f"Last backup: {name} | {size_mb:.1f} MB | {count} files | "
               f"{'partial' if partial else 'complete'} | {started.strftime('%Y-%m-%d %H:%M')}")
    if tg:
        tg.last_backup_info = summary
    _write_result({
        "time": started.strftime("%Y-%m-%d %H:%M:%S"),
        "kind": kind_bot,
        "status": "partial" if partial else "ok",
        "archive": name,
        "size_mb": round(size_mb, 1),
        "files": count,
        "errors": stats.get("errors", 0),
        "missing": stats.get("missing", 0),
        "encrypted": bool(stats.get("encrypted")),
        "vss": stats.get("vss", "off"),
        "verified": stats.get("verified") is True,
        "sha256": (stats.get("sha256") or "")[:16],
        "telegram_delivered": tg_delivered,
        "telegram_failed": tg_failed,
        "telegram_enabled": bool(tg_active),
        "cloud_ok": len(cloud_ok),
        "cloud_fail": len(cloud_fail),
        "cloud_enabled": bool(cloud_configured),
        "links": share_links,
        "log_tail": [ln for ln in (read_recent_logs(8) or "").splitlines() if ln.strip()][-5:],
    })
    return ("partial" if partial else "ok"), report


def _restic_job(cfg, tg, kind_bot, started, progress_cb, cancel_event):
    import restic_engine
    res = restic_engine.run_backup(cfg, log, progress_cb=progress_cb, cancel_event=cancel_event)
    status = res.get("status")
    if status == "cancelled":
        return "cancelled", "Backup cancelled by user."
    if status == "error" and not res.get("summary"):
        return "error", f"Incremental backup ({kind_bot}) failed:\n{str(res.get('message', ''))[:500]}"
    s = res.get("summary") or {}
    added = s.get("data_added", 0) / 1024 / 1024
    total = s.get("total_bytes_processed", 0) / 1024 / 1024
    icon = {"ok": "", "warn": ""}.get(status, "")
    lines = [
        f"{icon} New incremental snapshot ({kind_bot})",
        f"Snapshot: {s.get('snapshot_id', '')[:8]}",
        f"New: {s.get('files_new', 0)} | Changed: {s.get('files_changed', 0)} | "
        f"Unchanged: {s.get('files_unmodified', 0)}",
        f"Uploaded: {added:.1f} MB (of {total:.1f} MB scanned)",
        f"Time: {started.strftime('%Y-%m-%d %H:%M:%S')}",
    ]
    if res.get("errors"):
        lines.append(f"Unreadable files: {len(res['errors'])}")
    if res.get("missing"):
        lines.append(f"Missing sources: {len(res['missing'])}")
    if res.get("verified") is True:
        lines.append("Repository check: passed ")
    elif res.get("verified") is False:
        lines.append("Repository check: FAILED — see the log")
    report = "\n".join(lines)
    if tg and tg.is_configured() and cfg["telegram"].get("send_report", True):
        tg.send_message(report)
    summary = (f"Last snapshot: {s.get('snapshot_id', '')[:8]} | +{added:.1f} MB | "
               f"{started.strftime('%Y-%m-%d %H:%M')}")
    if tg:
        tg.last_backup_info = summary
    if status == "ok":
        final = "ok"
    elif status == "warn":
        final = "partial"
    else:
        final = "error"
    return final, report


@contextmanager
def _job_config(cfg, tg, cancel_event):
    with ExitStack() as stack:
        with CONFIG_LOCK:
            cfg = config_snapshot(cfg)
            stack.enter_context(cloud_uploader.use_config(cfg, cancel_event=cancel_event))
        use_telegram_config = getattr(tg, "use_config", None)
        if callable(use_telegram_config):
            stack.enter_context(use_telegram_config(cfg))
        yield cfg


def run_full_backup(cfg, tg=None, manual=False, progress_cb=None, cancel_event=None):
    if not _job_lock.acquire(blocking=False):
        return "busy"
    try:
        with _job_config(cfg, tg, cancel_event) as snapshot:
            return _run_backup_with_lease(snapshot, tg, manual, progress_cb, cancel_event)
    finally:
        _job_lock.release()


def _run_backup_with_lease(cfg, tg, manual, progress_cb, cancel_event, retry_budget=None):
    # The updater and backup worker share a cross-process lease. Checking only
    # status.json leaves a race between the check and stopping the worker.
    import sys
    from pathlib import Path
    root = Path(backup_engine.TOOL_ROOT).parent
    with ExitStack() as stack:
        home = root / "control" / "updates"
        if home.is_dir():
            if str(root) not in sys.path:
                sys.path.insert(0, str(root))
            from suite_update import update_lock, BusyError
            try:
                stack.enter_context(update_lock(home / "activity.lock"))
            except BusyError:
                log("Suite update is in progress; backup deferred.", "WARN")
                return "busy"
        return _run_full_backup_unlocked(cfg, tg, manual, progress_cb, cancel_event, retry_budget)


def _run_full_backup_unlocked(cfg, tg=None, manual=False, progress_cb=None, cancel_event=None,
                              retry_budget=None):
    """Complete mission: pre-hook -> copy -> deliver -> verify -> Telegram -> post-hook -> ping.

    Returns a status string: "ok" | "partial" | "warn" | "error" | "cancelled".
    Only "ok" is recorded as a successful backup.
    """
    if _is_cancelled(cancel_event):
        return "cancelled"
    kind_log = tr("core.scheduler.kind_manual") if manual else tr("core.scheduler.kind_scheduled")
    kind_bot = "manual" if manual else "scheduled"
    log(tr("core.scheduler.job_start", kind=kind_log))
    started = datetime.datetime.now()
    monitor.ping(cfg, "start")

    if not run_hook(cfg, "pre"):
        msg = f"Backup ({kind_bot}) aborted — the pre-backup command failed. See the log on the VPS."
        if tg:
            tg.send_message(msg)
        run_hook(cfg, "post", "error")
        monitor.ping(cfg, "fail", msg)
        return "error"

    status, report = "error", ""
    try:
        if cfg["backup"].get("engine", "zip") == "restic":
            status, report = _restic_job(cfg, tg, kind_bot, started, progress_cb, cancel_event)
        else:
            status, report = _zip_job(cfg, tg, kind_bot, started, progress_cb, cancel_event, retry_budget)
    finally:
        run_hook(cfg, "post", status)

    if status == "cancelled" or _is_cancelled(cancel_event):
        log(tr("core.scheduler.cancelled"), "WARN")
        if tg:
            tg.send_message("Backup cancelled by user.")
        return "cancelled"
    if status == "error":
        if tg:
            tg.send_message(report)
        monitor.ping(cfg, "fail", report)
        return "error"

    if status == "ok":
        if cfg["backup"].get("engine", "zip") == "zip":
            archive = backup_engine.LAST_STATS.get("archive", "")
            if archive:
                backup_engine.cleanup_old_local(
                    cfg, log=log, current_name=os.path.basename(archive),
                    current_signature=backup_engine.LAST_STATS.get("signature"))
                if backup_engine.LAST_STATS.get("verified") is True:
                    for remote in dict.fromkeys(cloud_uploader._normalized_remotes(cfg)):
                        if _is_cancelled(cancel_event):
                            return "cancelled"
                        cloud_uploader.apply_retention(remote, cfg, keep_name=os.path.basename(archive))
        if _is_cancelled(cancel_event):
            return "cancelled"
        record_successful_run(started, getattr(tg, "last_backup_info", "") if tg else "")
        monitor.ping(cfg, "", report)
    else:
        # Partial captures and exhausted delivery retries do not reset last success.
        monitor.ping(cfg, "fail", report)
    log(tr("core.scheduler.job_end",
           result=tr("core.scheduler.result_ok") if status == "ok" else tr("core.scheduler.result_warn")))
    return status


def run_with_retries(cfg, tg=None, manual=False, progress_cb=None, cancel_event=None):
    """Run the task with automatic retry on failure + Notice."""
    if not _job_lock.acquire(blocking=False):
        log(tr("core.scheduler.busy"), "WARN")
        if tg:
            tg.send_message("A backup is already running — this request was ignored.")
        return "busy"
    try:
        with _job_config(cfg, tg, cancel_event) as snapshot:
            scfg = snapshot["schedule"]
            attempts = 1 if manual else max(1, int(scfg.get("retry_count", 3)))
            delay = max(1, int(scfg.get("retry_delay_minutes", 10))) * 60
            budget = _RetryBudget(attempts - 1, delay, cancel_event)

            while not _is_cancelled(cancel_event):
                try:
                    status = _run_backup_with_lease(snapshot, tg, manual, progress_cb, cancel_event, budget)
                except Exception as e:
                    # An unexpected error may have occurred after the archive was published.
                    log(tr("core.scheduler.attempt_error", n=budget.attempt, err=e), "ERROR")
                    return "error"
                if status != "error":
                    return status
                if not budget.wait():
                    break

            if _is_cancelled(cancel_event):
                log(tr("core.scheduler.cancelled"), "WARN")
                return "cancelled"
            log(tr("core.scheduler.all_failed"), "ERROR")
            if tg and attempts > 1:
                tg.send_message("Backup failed after all retry attempts - check the log on the VPS.")
            return "error"
    finally:
        _job_lock.release()


class DailyScheduler:
    """Daily scheduling with fixed time + Catch up on a missed appointment + Alert when there are no successful copies."""

    def __init__(self, cfg, tg=None, progress_cb=None, announce=False):
        self.cfg = cfg
        self.tg = tg
        self.progress_cb = progress_cb
        self.announce = announce
        self._stop = threading.Event()
        self.cancel_event = threading.Event()  # Cancel the ongoing backup when stopped
        self.thread = None
        self._last_run_date = None
        self._started_at = datetime.datetime.now()
        self._last_alert = 0.0

    def start(self):
        self.thread = threading.Thread(target=self._loop, daemon=True)
        self.thread.start()
        threading.Thread(target=self._monitor_loop, name="backup-heartbeat", daemon=True).start()
        if self.cfg["schedule"].get("enabled", True):
            log(tr("core.scheduler.enabled", time=self.cfg["schedule"].get("time", "03:00")))
        else:
            log(tr("core.scheduler.disabled"))

    def stop(self):
        self._stop.set()
        self.cancel_event.set()

    def _parse_times(self):
        """Return sorted [(hh, mm)] from the active schedule mode."""
        scfg = self.cfg["schedule"]
        times = []
        if scfg.get("mode", "daily") == "times":
            for t in (scfg.get("times") or []):
                try:
                    hh, mm = map(int, str(t).split(":"))
                    if 0 <= hh < 24 and 0 <= mm < 60:
                        times.append((hh, mm))
                except (ValueError, TypeError):
                    continue
        if not times:
            try:
                hh, mm = map(int, scfg.get("time", "03:00").split(":"))
            except (ValueError, TypeError):
                hh, mm = 3, 0
            times = [(hh, mm)]
        return sorted(set(times))

    def _scheduled_time_today(self, now):
        hh, mm = self._parse_times()[0]
        return now.replace(hour=hh, minute=mm, second=0, microsecond=0)

    def _interval_hours(self):
        return max(1, int(self.cfg["schedule"].get("interval_hours", 6) or 6))

    def next_run(self, now=None):
        now = now or datetime.datetime.now()
        scfg = self.cfg["schedule"]
        if scfg.get("mode", "daily") == "interval":
            last = last_successful_run() or last_attempted_run() or now
            return last + datetime.timedelta(hours=self._interval_hours())
        times = self._parse_times()
        for hh, mm in times:
            t = now.replace(hour=hh, minute=mm, second=0, microsecond=0)
            if t > now:
                return t
        hh, mm = times[0]
        return (now + datetime.timedelta(days=1)).replace(hour=hh, minute=mm, second=0, microsecond=0)

    def _due(self, now):
        """Return whether a scheduled run is due (daily/times/interval)."""
        scfg = self.cfg["schedule"]
        if not scfg.get("enabled", True):
            return False
        last = last_successful_run()
        attempt = last_attempted_run()
        if scfg.get("mode", "daily") == "interval":
            # Use the MOST RECENT of success/attempt. Using only last_success made
            # a failed (partial) run re-trigger every loop.
            candidates = [d for d in (last, attempt) if d]
            ref = max(candidates) if candidates else self._started_at
            return (now - ref).total_seconds() >= self._interval_hours() * 3600
        # daily / times: due if any configured time today has passed and was not run.
        for hh, mm in self._parse_times():
            scheduled = now.replace(hour=hh, minute=mm, second=0, microsecond=0)
            if now < scheduled:
                continue
            if (last and last >= scheduled) or (attempt and attempt >= scheduled):
                continue
            return True
        return False

    def _wait_for_bot(self, timeout=90):
        wait = getattr(self.tg, "wait_ready", None)
        if callable(wait):
            wait(timeout)

    def _announce_start(self):
        if not (self.tg and self.tg.is_configured()):
            return
        last = last_successful_run()
        hours = float(self.cfg.get("monitoring", {}).get("alert_after_hours", 26) or 0)
        lines = [f"Backup service started on {socket.gethostname()}.",
                 f"Last successful backup: {last.strftime('%Y-%m-%d %H:%M') if last else 'never'}"
                 f" ({_ago(last)})"]
        if self.cfg["schedule"].get("enabled", True):
            lines.append(f"Next scheduled backup: {self.next_run().strftime('%Y-%m-%d %H:%M')}")
        else:
            lines.append("The daily schedule is disabled.")
        if hours and last and (datetime.datetime.now() - last).total_seconds() > hours * 3600:
            lines.append(f"No successful backup for more than {hours:g} hours — "
                         "the service was probably down.")
        self.tg.send_message("\n".join(lines))

    def _check_stale(self, now):
        """Warning if more than alert_after_hours Without a successful backup (Once every 12 An hour)."""
        hours = float(self.cfg.get("monitoring", {}).get("alert_after_hours", 26) or 0)
        if not hours or is_busy() or time.time() - self._last_alert < 12 * 3600:
            return
        ref = last_successful_run() or self._started_at
        if (now - ref).total_seconds() <= hours * 3600:
            return
        self._last_alert = time.time()
        last = last_successful_run()
        log(tr("core.scheduler.stale", hours=f"{hours:g}"), "ERROR")
        if self.tg:
            self.tg.send_message(
                f"No successful backup for more than {hours:g} hours!\n"
                f"Last success: {last.strftime('%Y-%m-%d %H:%M') if last else 'never'} ({_ago(last)}).\n"
                "Check the log on the VPS or send /backup.")

    def _loop(self):
        if self.announce:
            try:
                self._wait_for_bot()
                self._announce_start()
            except Exception as e:
                log(tr("core.scheduler.loop_error", err=e), "ERROR")
        self._last_beat = 0.0
        while not self._stop.is_set():
            try:
                now = datetime.datetime.now()
                if self._due(now):
                    if is_busy():
                        # A manual or bot job is already running. Do not mark the
                        # day as attempted; the scheduler will retry next cycle.
                        log(tr("core.scheduler.busy"), "WARN")
                    else:
                        self._last_run_date = now.date()
                        record_attempt(now)
                        late = (now - self._scheduled_time_today(now)).total_seconds() > 600
                        log(tr("core.scheduler.catchup") if late else tr("core.scheduler.scheduled_due"))
                        self._wait_for_bot(30)
                        run_with_retries(self.cfg, tg=self.tg, progress_cb=self.progress_cb,
                                         cancel_event=self.cancel_event)
            except Exception as e:
                log(tr("core.scheduler.loop_error", err=e), "ERROR")
            self._stop.wait(20)  # Check all 20 Again

    def _monitor_loop(self):
        """Emit the external heartbeat and stale check independently of backups.

        The backup loop can block for hours inside run_with_retries, so these
        signals must not depend on it or the dead-man switch raises false alarms.
        """
        while not self._stop.is_set():
            try:
                self._check_stale(datetime.datetime.now())
                monitor.heartbeat(self.cfg)
            except Exception as e:
                log(tr("core.scheduler.loop_error", err=e), "ERROR")
            if self._stop.wait(60):
                break
