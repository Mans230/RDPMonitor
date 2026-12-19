"""Optional independent heartbeat receiver. Run one instance on a second host."""
from contextlib import closing
import hashlib
import hmac
from http.client import HTTPSConnection
import json
import logging
from pathlib import Path
import re
import sqlite3
import sys
from threading import Thread
import time
from urllib.parse import urlsplit
import uuid


SCHEMA = """
CREATE TABLE IF NOT EXISTS contacts (
 host TEXT PRIMARY KEY, state TEXT NOT NULL, since INTEGER NOT NULL,
 last_contact INTEGER, last_outage_s INTEGER, delivered_at INTEGER);
CREATE TABLE IF NOT EXISTS pending (
 id INTEGER PRIMARY KEY AUTOINCREMENT, host TEXT NOT NULL, body TEXT NOT NULL,
 due INTEGER NOT NULL, failures INTEGER NOT NULL DEFAULT 0);
CREATE INDEX IF NOT EXISTS by_host ON pending(host, id);
"""


def credential(value):
    # Require the shape of secrets.token_urlsafe(32). Random generation is
    # essential and cannot be established from a string alone.
    if (not isinstance(value, str) or not re.fullmatch(r"[A-Za-z0-9_-]{43}", value)
            or len(set(value)) < 16):
        raise ValueError("Invalid credential")
    return hashlib.sha256(value.encode("ascii")).digest()


def interval(seconds):
    if type(seconds) is not int or not 90 <= seconds <= 86400:
        raise ValueError("Invalid grace period")
    return seconds


def webhook(url):
    if not isinstance(url, str) or not re.fullmatch(r"[!-~]+", url):
        raise ValueError("Invalid webhook")
    target = urlsplit(url)
    if (target.scheme != "https" or not target.hostname or target.username is not None
            or "#" in url or "\\" in url or target.port == 0):
        raise ValueError("Invalid webhook")
    path = (target.path or "/") + ("?" + target.query if target.query else "")

    def post(body):
        headers = {"Content-Type": "application/json", "Idempotency-Key": json.loads(body)["id"]}
        with closing(HTTPSConnection(target.hostname, target.port, timeout=5)) as conn:
            conn.request("POST", path, body.encode("utf-8"), headers)
            with conn.getresponse() as response:
                return 200 <= response.status < 300

    return post


class Watch:
    def __init__(self, config, clock=time.time, send=None):
        if set(config) - {"database", "port", "status_token", "hosts", "webhook_url"}:
            raise ValueError("Unknown configuration option")
        self.database = Path(config["database"])
        self.port = config.get("port", 8765)
        if not self.database.is_absolute() or type(self.port) is not int or not 1 <= self.port <= 65535:
            raise ValueError("Invalid database or port")
        self.clock = clock
        self.send = webhook(config["webhook_url"])
        if send is not None:
            self.send = send
        self.status_key = credential(config["status_token"])
        self.keys = {}
        self.grace = {}
        for host, settings in config["hosts"].items():
            if (not re.fullmatch(r"[a-z0-9][a-z0-9_-]{0,31}", host)
                    or set(settings) - {"token", "grace_s", "first_grace_s"}):
                raise ValueError("Invalid host configuration")
            key = credential(settings["token"])
            if key == self.status_key or key in self.keys:
                raise ValueError("Credentials must be unique")
            self.keys[key] = host
            self.grace[host] = (interval(settings.get("grace_s", 180)),
                                interval(settings.get("first_grace_s", 600)))
        if not self.grace:
            raise ValueError("Missing hosts")
        with closing(self.connect()) as db, db:
            db.executescript(SCHEMA)
            now = int(clock())
            db.executemany("INSERT OR IGNORE INTO contacts(host,state,since) VALUES (?,'waiting',?)",
                           [(host, now) for host in self.grace])
        self.tick()

    def connect(self):
        db = sqlite3.connect(self.database)
        db.row_factory = sqlite3.Row
        return db

    @staticmethod
    def enqueue(db, host, kind, at, last_contact, duration_s):
        body = json.dumps(dict(id=uuid.uuid4().hex, host=host, kind=kind, at=at,
                               last_contact=last_contact, duration_s=duration_s))
        db.execute("INSERT INTO pending(host,body,due) VALUES (?,?,?)", (host, body, at))

    def observe(self, db, host, now, pulse):
        row = db.execute("SELECT * FROM contacts WHERE host=?", (host,)).fetchone()
        state, since, last = row["state"], row["since"], row["last_contact"]
        outage = row["last_outage_s"]
        grace, first_grace = self.grace[host]
        now = max(now, since, last if last is not None else since)
        # Check the prior deadline even on receipt. Otherwise a pulse arriving
        # between sweeps (or just after downtime) could erase an entire outage.
        if state in ("waiting", "online"):
            deadline = since + first_grace if last is None else last + grace
            if now >= deadline:
                state = "unconfirmed" if last is None else "offline"
                kind = "missing_first" if last is None else "outage"
                self.enqueue(db, host, kind, deadline, last, deadline - since)
                since = deadline
            elif not pulse:
                return
        elif not pulse:
            return

        if pulse:
            if state == "offline":
                outage = now - since
                self.enqueue(db, host, "recovery", now, last, outage)
            elif state == "unconfirmed":
                self.enqueue(db, host, "first_contact", now, None, now - since)
            if state != "online":
                state, since = "online", now
            last = now
        db.execute("UPDATE contacts SET state=?,since=?,last_contact=?,last_outage_s=? WHERE host=?",
                   (state, since, last, outage, host))

    def tick(self):
        with closing(self.connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            now = int(self.clock())
            for host in self.grace:
                self.observe(db, host, now, False)
        self.evaluated_at = now

    def pulse(self, host):
        with closing(self.connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            self.observe(db, host, int(self.clock()), True)

    def deliver_one(self):
        # One dispatcher. A failed head blocks only that host's later events.
        with closing(self.connect()) as db:
            rows = db.execute("""SELECT * FROM pending WHERE due<=? AND id IN
                (SELECT MIN(id) FROM pending GROUP BY host) ORDER BY due,id""",
                              (int(self.clock()),)).fetchall()
            event = next((row for row in rows if row["host"] in self.grace), None)
        if event is None:
            return False
        try:
            delivered = self.send(event["body"])
        except Exception:
            delivered = False  # Transport exceptions may contain credentials.
        now = int(self.clock())
        with closing(self.connect()) as db, db:
            if delivered:
                db.execute("DELETE FROM pending WHERE id=?", (event["id"],))
                db.execute("UPDATE contacts SET delivered_at=? WHERE host=?", (now, event["host"]))
            else:
                delay = min(900, 15 * 2 ** min(event["failures"], 6))
                db.execute("UPDATE pending SET due=?,failures=failures+1 WHERE id=?",
                           (now + delay, event["id"]))
        return True

    def status(self):
        hosts = {}
        with closing(self.connect()) as db:
            db.execute("BEGIN")
            now = int(self.clock())
            evaluated = self.evaluated_at
            stale = not 0 <= now - evaluated <= 15
            for host in self.grace:
                row = db.execute("SELECT * FROM contacts WHERE host=?", (host,)).fetchone()
                head = db.execute("""SELECT COUNT(*) OVER (), failures, due
                    FROM pending WHERE host=? ORDER BY id LIMIT 1""", (host,)).fetchone()
                count, failures, due = head or (0, 0, None)
                duration = max(0, now - row["since"])
                online = row["state"] == "online" and now < row["last_contact"] + self.grace[host][0]
                hosts[host] = dict(row, duration_s=duration,
                                   uptime_s=duration if online and not stale else None,
                                   pending=count, failures=failures, next_attempt_at=due)
        return {"now": now, "evaluated_at": evaluated, "evaluation_stale": stale, "hosts": hosts}

    def __call__(self, env, start_response):
        def reply(status, body=b""):
            start_response(status, [("Cache-Control", "no-store"), ("Content-Type", "application/json")])
            return [body]

        path = env["PATH_INFO"]
        if (env.get("REQUEST_URI") != path or env.get("QUERY_STRING") or not path.isascii()
                or env.get("CONTENT_LENGTH") not in (None, "", "0") or env.get("HTTP_TRANSFER_ENCODING")):
            return reply("404 Not Found")
        try:
            if env["REQUEST_METHOD"] == "POST" and path.startswith("/pulse/"):
                key = hashlib.sha256(path[7:].encode("ascii")).digest()
                host = self.keys.get(key)
                if host:
                    self.pulse(host)
                    return reply("204 No Content")
            if env["REQUEST_METHOD"] == "GET" and path == "/status":
                auth = env.get("HTTP_AUTHORIZATION", "")
                if auth.startswith("Bearer ") and auth.isascii():
                    key = hashlib.sha256(auth[7:].encode("ascii")).digest()
                    if hmac.compare_digest(self.status_key, key):
                        return reply("200 OK", json.dumps(self.status()).encode("utf-8"))
        except sqlite3.Error:
            return reply("503 Service Unavailable")
        return reply("404 Not Found")


def repeat(job, seconds):
    while True:
        try:
            if job():  # Drain ready events without waiting between them.
                continue
        except sqlite3.Error:
            pass
        time.sleep(seconds)


def unique_keys(pairs):
    settings = dict(pairs)
    if len(settings) != len(pairs):
        raise ValueError("Duplicate configuration key")
    return settings


def main(path):
    from waitress import create_server

    with open(path, encoding="utf-8") as file:
        watch = Watch(json.load(file, object_pairs_hook=unique_keys))
    server = create_server(watch, host="127.0.0.1", port=watch.port, max_request_body_size=1,
                           max_request_header_size=8192, expose_tracebacks=False)
    for job, seconds in ((watch.tick, 5), (watch.deliver_one, 1)):
        Thread(target=repeat, args=(job, seconds), daemon=True).start()
    server.run()


if __name__ == "__main__":
    logging.disable(logging.CRITICAL)
    if len(sys.argv) != 2:
        raise SystemExit("Usage: offline_watch.py PRIVATE_CONFIG_FILE")
    try:
        main(sys.argv[1])
    except Exception:
        raise SystemExit("Cannot run offline watch. Check configuration, database and listener.") from None
