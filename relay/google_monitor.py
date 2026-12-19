"""Read-only Google account monitoring. Listens only behind the local HTTPS proxy."""
from collections import deque
from contextlib import closing
import hashlib
import json
from pathlib import Path
import secrets
import socket
import sqlite3
from threading import Lock, Thread
import time

import cachecontrol
from flask import Flask, abort, jsonify, request
from google.auth.exceptions import GoogleAuthError, TransportError
from google.auth.transport.requests import Request
from google.oauth2.id_token import verify_oauth2_token
import psutil
import requests
from waitress import serve
import machines
import backup_evidence
import extra_readings

ROOT = Path(__file__).resolve().parent
LIFETIME = 30 * 86400


def create(config, database, read, verify=verify_oauth2_token, clock=time.time):
    if not all(config.get(k) for k in ("owner", "audience", "proxy")):
        raise ValueError("Incomplete Google account configuration")
    app = Flask(__name__, static_folder=None)
    app.config["MAX_CONTENT_LENGTH"] = 16384
    transport = Request(session=cachecontrol.CacheControl(requests.Session()))
    lock = Lock()
    pending = {}
    attempts = deque()
    with closing(sqlite3.connect(database)) as conn:
        conn.execute("CREATE TABLE IF NOT EXISTS sessions (digest TEXT PRIMARY KEY, owner TEXT, expires INTEGER)")

    @app.before_request
    def guard():
        if not secrets.compare_digest(request.headers.get("X-Monitor-Proxy", "").encode(), config["proxy"].encode()):
            abort(404)
        if request.content_length and request.content_length > 16384:
            abort(413)
        body_allowed = request.method == "POST" and request.path in {
            "/google/start", "/google/publish", "/google/policy", "/google/team", "/google/snooze",
            "/google/tools", "/google/planner"}
        if request.query_string or (request.content_length and not body_allowed):
            abort(400)

    @app.after_request
    def private(response):
        response.headers["Cache-Control"] = "no-store"
        return response

    def bearer():
        kind, _, token = request.headers.get("Authorization", "").partition(" ")
        if kind != "Bearer" or not 1 <= len(token) <= 8192 or not token.isascii():
            abort(401)
        return token

    @app.post("/google/challenge")
    def challenge():
        with lock:
            now = clock()
            for item in list(pending):
                if pending[item] <= now:
                    del pending[item]
            if len(pending) >= 256:
                abort(429)
            nonce = secrets.token_urlsafe(32)
            pending[nonce] = now + 180
        return jsonify(nonce=nonce)

    @app.post("/google/login")
    def login():
        token = bearer()
        nonce = request.headers.get("X-Login-Nonce", "")
        with lock:
            now = clock()
            if pending.pop(nonce, 0) <= now:
                abort(401)
            while attempts and attempts[0] <= now - 60:
                attempts.popleft()
            if len(attempts) >= 30:
                abort(429)
            attempts.append(now)
        try:
            def fetch(url, **kwargs):
                return transport(url, **dict(kwargs, timeout=6))
            claims = verify(token, fetch, audience=config["audience"])
        except TransportError:
            abort(503)
        except (ValueError, KeyError, TypeError, GoogleAuthError):
            abort(401)
        if (claims.get("nonce") != nonce or claims.get("aud") != config["audience"]
                or claims.get("iss") not in ("accounts.google.com", "https://accounts.google.com")
                or claims.get("email_verified") is not True):
            abort(401)
        owner = claims.get("sub")
        if not isinstance(owner, str) or not owner or len(owner) > 255:
            abort(401)
        if not machines.allowed(config, owner):
            abort(403)
        session = secrets.token_urlsafe(32)
        with closing(sqlite3.connect(database)) as conn, conn:
            conn.execute("DELETE FROM sessions WHERE expires<=?", (now,))
            conn.execute("INSERT OR REPLACE INTO accounts VALUES(?,?)", (owner, claims.get("email", "")))
            conn.execute("INSERT INTO sessions VALUES (?,?,?)",
                         (hashlib.sha256(session.encode()).hexdigest(), owner, int(now)+LIFETIME))
        return jsonify(session=session)

    def session_digest():
        token = bearer()
        if len(token) != 43:
            abort(401)
        return hashlib.sha256(token.encode()).hexdigest()

    machines.install(app, config, database, read, session_digest, clock)
    return app


class Sampler:
    """Collect aggregate counts and rates only. Never return account names or processes."""
    def __init__(self):
        self.history = machines.Readings()
        self.collector = None
        self.last = None
        self.lock = Lock()

    def sample(self):
        ts = int(time.time())
        ram = psutil.virtual_memory()
        cpu = psutil.cpu_percent()
        net = psutil.net_io_counters()
        stamp = time.monotonic()
        down = up = None
        if self.last and net:
            before, previous = self.last
            duration = stamp-before
            if (0 < duration <= 10 and net.bytes_recv >= previous.bytes_recv
                    and net.bytes_sent >= previous.bytes_sent):
                down = (net.bytes_recv-previous.bytes_recv)/duration
                up = (net.bytes_sent-previous.bytes_sent)/duration
        self.last = (stamp, net) if net else None
        disks = []
        for drive in psutil.disk_partitions():
            try:
                usage = psutil.disk_usage(drive.mountpoint)
            except OSError:
                continue
            disks.append(dict(mount=drive.mountpoint, pct=usage.percent, free=usage.free, total=usage.total))
        try:
            sessions = [None] * len(psutil.users())
        except (OSError, psutil.Error):
            sessions = None
        row = dict(ts=ts, hostname=socket.gethostname(), uptime_s=int(ts-psutil.boot_time()),
                   cpu=dict(pct=cpu), ram=dict(pct=ram.percent, total=ram.total, used=ram.total-ram.available),
                   down_bps=down, up_bps=up, sessions=sessions, disks=disks, backup=backup_evidence.read())
        with self.lock:
            self.history.append(row)

    def run(self):
        psutil.cpu_percent()
        while True:
            time.sleep(2)
            try:
                self.sample()
            except (OSError, psutil.Error):
                continue

    def read(self, view=None):
        with self.lock:
            data = self.history.read(time.time(), view)
            if data and view == "fleet" and self.collector:
                data["extra"] = self.collector.latest
            return data


if __name__ == "__main__":
    proc = psutil.Process()
    proc.cpu_affinity([0])
    proc.nice(psutil.BELOW_NORMAL_PRIORITY_CLASS)
    sampler = Sampler()
    config = json.loads((ROOT/"google.json").read_text())
    archive = ROOT / "windows.zip"
    if archive.is_file():
        config["archive"] = archive
        with archive.open("rb") as package:
            config["installer_sha256"] = hashlib.file_digest(package, "sha256").hexdigest()
    app = create(config, ROOT/"sessions"/"google.db", sampler.read)
    sampler.collector = extra_readings.Collector().start()
    Thread(target=sampler.run, daemon=True).start()
    app.extensions["fleet"].start()
    serve(app, host="127.0.0.1", port=18444, threads=3, connection_limit=32,
          max_request_header_size=16384, max_request_body_size=16384, channel_timeout=20)
