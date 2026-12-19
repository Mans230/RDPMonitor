"""Bounded account directory and read-only Windows publishing endpoints."""
from collections import deque
from contextlib import closing
from dataclasses import dataclass
import math
import secrets
import socket
import sqlite3

import backup_evidence
import extra_readings
import fleet_health
import google_push
from threading import Lock

from flask import abort, jsonify, request, send_file

MAX_DOWNLOADS = 3


class Readings:
    def __init__(self):
        self.live = deque(maxlen=151)
        self.minutes = deque(maxlen=1441)
        self.network = deque(maxlen=150)
        self.latest = None

    def append(self, row):
        ts = row["ts"]
        point = dict(t=ts, c=row["cpu"]["pct"], r=row["ram"]["pct"])
        self.live.append(point)
        if not self.minutes or ts - self.minutes[-1]["t"] >= 60:
            self.minutes.append(point)
        if self.latest:
            start = self.latest["ts"]
            dt = ts - start
            down, up = row.get("down_bps"), row.get("up_bps")
            if 0 < dt <= 10 and down is not None and up is not None:
                self.network.append(dict(start=start, t=ts, seconds=dt,
                                         down_bytes=round(dt*down), up_bytes=round(dt*up)))
        self.latest = row

    def read(self, now, view=None):
        if not self.latest:
            return None
        row = self.latest.copy()
        row.pop("extra", None)
        if view in (None, "history"):
            row.update(points=list(self.minutes), live_history=list(self.live))
        if view in (None, "network") and self.network and self.network[-1]["t"] == row["ts"]:
            row["network"] = dict(sampled_at=row["ts"], as_of=max(now, row["ts"]),
                                  status="measured", points=list(self.network))
        return row


def valid_text(value, size):
    if not isinstance(value, str) or not value.isprintable() or not value.strip() or len(value) > size:
        abort(400)
    return value.strip()


def measurement(body, name, now):
    def number(key, maximum=2**60, optional=False, integer=False):
        value = body.get(key)
        if value is None and optional:
            return None
        if type(value) not in (int, float) or not 0 <= value <= maximum or not math.isfinite(value):
            abort(400)
        return int(value) if integer else value

    if not isinstance(body, dict):
        abort(400)
    # Reject buffered samples instead of stamping an old reading as live.
    ts = number("ts", integer=True)
    if not -10 <= now - ts <= 30:
        abort(400)
    drives = body.get("disks")
    if not isinstance(drives, list) or len(drives) > 32:
        abort(400)
    disks = []
    for drive in drives:
        if not isinstance(drive, dict):
            abort(400)
        free, total = drive.get("free"), drive.get("total")
        if type(free) is not int or type(total) is not int or not 0 <= free <= total <= 2**60 or total == 0:
            abort(400)
        disks.append(dict(mount=valid_text(drive.get("mount"), 64), free=free, total=total,
                          pct=round(100*(total-free)/total, 1)))
    total = number("total", integer=True)
    if not total:
        abort(400)
    used = number("used", total, integer=True)
    count = number("count", 1024, optional=True, integer=True)
    try:
        evidence = backup_evidence.validate(body.get("backup"), now)
        # Older publishers may already use "extra" for unrelated data.
        extra = extra_readings.validate(body.get("diagnostics"), now)
    except (ValueError, TypeError, RecursionError, OverflowError):
        abort(400)
    return dict(hostname=name, backup=evidence, extra=extra, ts=min(ts, int(now)), uptime_s=number("uptime", integer=True),
                cpu=dict(pct=number("cpu", 100)), ram=dict(used=used, total=total, pct=round(100*used/total, 1)),
                sessions=None if count is None else [None]*count, disks=disks,
                down_bps=number("down", 10**14, True), up_bps=number("up", 10**14, True))


@dataclass
class Invitation:
    expires: float
    owner: str
    ticket: str
    publisher: str = ""
    label: str = ""
    code: str = ""
    attempts: int = 0
    downloads: int = 0


def allowed(config, owner):
    if owner == config["owner"]:
        return True
    if config.get("shared_accounts") is not True:
        return False
    # Optional restriction for personal installations using team grants.
    if "team_subjects" not in config:
        return True
    subjects = config["team_subjects"]
    return isinstance(subjects, list) and owner in subjects


def install(app, config, database, local_read, digest, clock):
    pending, samples = {}, {}
    lock = Lock()
    with closing(sqlite3.connect(database)) as conn:
        conn.executescript("""
        CREATE TABLE IF NOT EXISTS machines (
            id TEXT PRIMARY KEY, owner TEXT NOT NULL, label TEXT NOT NULL, publisher TEXT UNIQUE NOT NULL);
        CREATE TABLE IF NOT EXISTS accounts (owner TEXT PRIMARY KEY, email TEXT NOT NULL);
        """)

    def account(conn):
        row = conn.execute("SELECT owner FROM sessions WHERE digest=? AND expires>?", (digest(), clock())).fetchone()
        if not row or not allowed(config, row[0]):
            abort(401)
        return row[0]

    def snapshot():
        # Copy references under the publisher lock, never hold it for disk writes.
        with lock:
            rows = {vm: history.latest for vm, history in samples.items()}
        rows["local"] = local_read("fleet")
        return rows

    push = google_push.install(app, config, database, account, digest, clock)
    fleet_health.install(app, config, database, account, clock, snapshot, push, allowed)

    def email(conn, owner):
        row = conn.execute("SELECT email FROM accounts WHERE owner=?", (owner,)).fetchone()
        return row[0] if row else ""

    def publisher(conn, key):
        return conn.execute("SELECT id,owner,label FROM machines WHERE publisher=?", (key,)).fetchone()

    def prune():
        now = clock()
        for key, entry in list(pending.items()):
            if entry.expires <= now:
                del pending[key]
        return now

    def invitation(ticket):
        if len(ticket) != 43 or not ticket.isascii():
            return None
        return next((entry for entry in pending.values()
                     if secrets.compare_digest(entry.ticket, ticket)), None)

    @app.post("/google/invite")
    def invite():
        with lock, closing(sqlite3.connect(database)) as conn:
            owner = account(conn)
            session = digest()
            if not config.get("installer_sha256"):
                abort(503)
            now = prune()
            entry = pending.get(session)
            if request.headers.get("X-VM-Link") == "new" or (
                    entry and not entry.publisher and entry.downloads >= MAX_DOWNLOADS):
                pending.pop(session, None)
            if session not in pending:
                if len(pending) >= 128:
                    abort(429)
                pending[session] = Invitation(now+600, owner, secrets.token_urlsafe(32))
            entry = pending[session]
            return jsonify(ticket=entry.ticket, sha256=config["installer_sha256"],
                           pending=bool(entry.publisher), expires_in=math.ceil(entry.expires-now),
                           can_download=entry.downloads < MAX_DOWNLOADS)

    @app.get("/google/windows.zip")
    def download():
        ticket = request.headers.get("X-VM-Link", "")
        with lock:
            prune()
            entry = invitation(ticket)
            if not entry or entry.downloads >= MAX_DOWNLOADS:
                abort(404)
            entry.downloads += 1
        return send_file(config["archive"], as_attachment=True, conditional=False)

    @app.post("/google/start")
    def start():
        key = digest()
        body = request.get_json()
        label = valid_text(body.get("name") if isinstance(body, dict) else None, 64)
        ticket = valid_text(body.get("ticket"), 43)
        if not ticket.isascii():
            abort(400)
        with lock, closing(sqlite3.connect(database)) as conn:
            now = prune()
            entry = invitation(ticket)
            if not entry or entry.publisher:
                abort(410)
            if publisher(conn, key) or any(other.publisher == key for other in pending.values()):
                abort(409)
            entry.publisher = key
            entry.label = label
            entry.code = f"{secrets.randbelow(1000000):06d}"
            return jsonify(code=entry.code, expires_in=math.ceil(entry.expires-now))

    @app.post("/google/claim")
    def claim():
        with lock, closing(sqlite3.connect(database)) as conn, conn:
            owner = account(conn)
            session = digest()
            prune()
            entry = pending.get(session)
            if not entry or entry.owner != owner:
                abort(410)
            if not entry.publisher:
                abort(409)
            if not secrets.compare_digest(entry.code.encode(), request.headers.get("X-VM-Link", "").encode()):
                entry.attempts += 1
                if entry.attempts >= 5:
                    del pending[session]
                    abort(429)
                abort(422)
            if (conn.execute("SELECT count(*) FROM machines WHERE owner=?", (owner,)).fetchone()[0] >= 32
                    or conn.execute("SELECT count(*) FROM machines").fetchone()[0] >= 256):
                return jsonify(error="Machine limit reached"), 507
            vm = secrets.token_hex(16)
            conn.execute("INSERT INTO machines VALUES(?,?,?,?)", (vm, owner, entry.label, entry.publisher))
            del pending[session]
        return jsonify(id=vm)

    @app.post("/google/status")
    def status():
        key = digest()
        ticket = request.headers.get("X-VM-Link")
        with lock, closing(sqlite3.connect(database)) as conn:
            now = prune()
            invited = invitation(ticket) if ticket is not None else None
            if ticket is not None and not invited:
                abort(400)
            vm = publisher(conn, key)
            if vm:
                if invited and invited.owner != vm[1]:
                    abort(409)
                return jsonify(id=vm[0], email=email(conn, vm[1]))
            entry = next((v for v in pending.values() if v.publisher == key), None)
            if entry:
                if invited:
                    if invited is not entry:
                        abort(409)
                    return jsonify(pending=True, code=entry.code, expires_in=math.ceil(entry.expires-now))
                return jsonify(pending=True)
        abort(410)

    @app.post("/google/unlink")
    def unlink():
        key = digest()
        with lock, closing(sqlite3.connect(database)) as conn, conn:
            vm = publisher(conn, key)
            if vm:
                conn.execute("DELETE FROM machines WHERE publisher=?", (key,))
                fleet_health.forget(conn, vm[1], vm[0])
                samples.pop(vm[0], None)
            for session, entry in list(pending.items()):
                if key == entry.publisher:
                    del pending[session]
        return "", 204

    @app.post("/google/logout")
    def logout():
        session = digest()
        with lock, closing(sqlite3.connect(database)) as conn, conn:
            pending.pop(session, None)
            conn.execute("DELETE FROM sessions WHERE digest=?", (session,))
        return "", 204

    @app.post("/google/publish")
    def publish():
        key = digest()
        with lock, closing(sqlite3.connect(database)) as conn:
            vm = publisher(conn, key)
            if not vm:
                abort(401)
            row = measurement(request.get_json(), vm[2], clock())
            history = samples.setdefault(vm[0], Readings())
            if history.latest and row["ts"] <= history.latest["ts"]:
                abort(409)
            if history.latest and row["extra"] is None:
                prior = history.latest.get("extra")
                if prior and 0 <= row["ts"] - prior["at"] <= 45:
                    row["extra"] = prior
            history.append(row)
        return "", 204

    @app.get("/google/machines")
    def machines():
        with closing(sqlite3.connect(database)) as conn:
            owner = account(conn)
            result = []

            def add(vm, name, row):
                online = bool(row and 0 <= clock() - row["ts"] <= 45)
                item = dict(id=vm, name=name, online=online)
                if online:
                    item.update(cpu=row["cpu"]["pct"], ram=row["ram"]["pct"])
                result.append(item)

            if owner == config["owner"]:
                row = local_read("summary")
                add("local", row["hostname"] if row else socket.gethostname(), row)
            with lock:
                for vm, label in conn.execute("SELECT id,label FROM machines WHERE owner=? ORDER BY label,id", (owner,)):
                    add(vm, label, samples[vm].latest if vm in samples else None)
            return jsonify(email=email(conn, owner), machines=result)

    @app.get("/google/overview")
    def overview():
        vm = request.headers.get("X-VM-Id", "local")
        view = request.headers.get("X-VM-View")
        with closing(sqlite3.connect(database)) as conn:
            owner = account(conn)
            if view not in (None, "summary", "history", "network"):
                abort(400)
            if vm == "local" and owner == config["owner"]:
                data = local_read(view)
            else:
                with lock:
                    if not conn.execute("SELECT 1 FROM machines WHERE id=? AND owner=?", (vm, owner)).fetchone():
                        abort(404)
                    data = samples[vm].read(clock(), view) if vm in samples else None
        now = clock()
        if not data or not 0 <= now-data["ts"] <= 45:
            abort(503)
        return jsonify(**data, sample_age=now-data["ts"])
