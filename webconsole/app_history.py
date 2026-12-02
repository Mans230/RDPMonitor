"""Minute samples of advertised executable groups in the web console."""
from contextlib import closing
import math
from pathlib import Path
import re
import sqlite3
import time
from urllib.parse import parse_qs


MINUTE = 60
BUCKETS = 1440
MAX_APPS = 60
MAX_SAMPLE_AGE = 10
MAX_NAME = 255
INVALID_NAME_CHAR = re.compile(r'[\x00-\x1f\x7f\ud800-\udfff<>:"/\\|?*]')
INVALID_ESCAPE = re.compile(r'%(?![0-9a-fA-F]{2})')


def valid_app_name(name):
    return (isinstance(name, str) and 0 < len(name) <= MAX_NAME
            and bool(name.strip()) and not INVALID_NAME_CHAR.search(name))


def app_from_query(query):
    # One UTF-8 code point can take four percent-encoded bytes.
    if len(query) > 12 * (MAX_NAME + 3) + 1 or INVALID_ESCAPE.search(query):
        raise ValueError("Invalid app name.")
    params = parse_qs(query, keep_blank_values=True, strict_parsing=True,
                      errors="strict", max_num_fields=1)
    name, = params.get("app", ())
    if not valid_app_name(name):
        raise ValueError("Invalid app name.")
    return name


class AppHistory:
    def __init__(self, path):
        self.path = Path(path).absolute()
        self._last_minute = None

    def record(self, apps, cores, *, sampled_at, now=None):
        now = time.time() if now is None else now
        if not 0 <= now - sampled_at <= MAX_SAMPLE_AGE or not cores or cores < 1:
            return
        minute = int(now // MINUTE) * MINUTE
        if sampled_at < minute or minute == self._last_minute:
            return

        rows = []
        for app in apps[:MAX_APPS]:
            name, cpu, ram = app.get("app"), app.get("cpu"), app.get("ram")
            if (valid_app_name(name) and isinstance(cpu, (int, float))
                    and math.isfinite(cpu) and cpu >= 0
                    and isinstance(ram, int) and 0 <= ram <= 2**63 - 1):
                rows.append((minute, name, cpu / cores, ram))

        cutoff = minute - (BUCKETS - 1) * MINUTE
        with closing(sqlite3.connect(self.path, timeout=1)) as db, db:
            db.execute("PRAGMA foreign_keys = ON")
            db.execute("BEGIN IMMEDIATE")
            db.execute("CREATE TABLE IF NOT EXISTS app_minutes (t INTEGER PRIMARY KEY)")
            db.execute("""
                CREATE TABLE IF NOT EXISTS app_points (
                    t INTEGER NOT NULL REFERENCES app_minutes(t) ON DELETE CASCADE,
                    app TEXT NOT NULL, cpu REAL NOT NULL, ram INTEGER NOT NULL,
                    PRIMARY KEY (t, app)
                ) WITHOUT ROWID
            """)
            db.execute("CREATE INDEX IF NOT EXISTS app_points_by_name ON app_points(app, t)")
            inserted = db.execute("INSERT INTO app_minutes(t) VALUES (?) ON CONFLICT DO NOTHING", (minute,))
            if inserted.rowcount:
                db.executemany("INSERT INTO app_points(t, app, cpu, ram) VALUES (?, ?, ?, ?)", rows)
                db.execute("DELETE FROM app_minutes WHERE t NOT BETWEEN ? AND ?", (cutoff, minute))
        self._last_minute = minute

    def points(self, app, *, now=None):
        now = time.time() if now is None else now
        minute = int(now // MINUTE) * MINUTE
        cutoff = minute - (BUCKETS - 1) * MINUTE
        try:
            self.path.stat()
        except FileNotFoundError:
            return []
        with closing(sqlite3.connect(self.path.as_uri() + "?mode=ro", uri=True, timeout=1)) as db:
            try:
                rows = db.execute("""
                    SELECT t, cpu, ram FROM app_points
                    WHERE app = ? AND t BETWEEN ? AND ? ORDER BY t LIMIT ?
                """, (app, cutoff, minute, BUCKETS)).fetchall()
            except sqlite3.OperationalError as exc:
                # A database that was connected to but never written has no table
                # yet. That is an empty history, not a damaged one; only a
                # genuinely unreadable database is an error.
                if "no such table" not in str(exc):
                    raise
                rows = []
        return [{"t": t, "cpu": cpu, "ram": ram} for t, cpu, ram in rows]
