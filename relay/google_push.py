"""Opt-in FCM HTTP v1 delivery for the Google relay's background worker."""
import base64
from contextlib import closing
import hashlib
import logging
from pathlib import Path
import re
import sqlite3

from flask import abort, request
from google.auth.transport.requests import Request
from google.oauth2 import service_account
import requests

LOG = logging.getLogger(__name__)
SCOPE = "https://www.googleapis.com/auth/firebase.messaging"


def _binding(session):
    # Do not publish even the session database key to the provider.
    value = hashlib.sha256(("push-v1:" + session).encode("ascii")).digest()
    return base64.urlsafe_b64encode(value).decode("ascii").rstrip("=")


def _credentials(config):
    path = config.get("fcm_credentials")
    if not path:
        return None
    try:
        if not Path(path).is_absolute():
            raise ValueError()
        credentials = service_account.Credentials.from_service_account_file(path, scopes=[SCOPE])
        if not re.fullmatch(r"[a-z][a-z0-9-]{4,28}[a-z0-9]", credentials.project_id or ""):
            raise ValueError()
        return credentials
    except Exception:
        # Keep monitoring functional. Never include a key path or provider error.
        LOG.warning("FCM configuration unavailable. Push disabled.")
        return None


def _unregistered(response):
    if response.status_code != 404:
        return False
    details = response.json().get("error", {}).get("details", [])
    return any(item.get("@type") == "type.googleapis.com/google.firebase.fcm.v1.FcmError"
               and item.get("errorCode") == "UNREGISTERED" for item in details)


class Dispatcher:
    def __init__(self, database, clock, credentials):
        self.database = database
        self.clock = clock
        self.credentials = credentials
        self.available = credentials is not None
        if self.available:
            self.url = f"https://fcm.googleapis.com/v1/projects/{credentials.project_id}/messages:send"
            self.transport = Request()

    def _authorize(self, *args, **kwargs):
        return self.transport(*args, **dict(kwargs, timeout=5, allow_redirects=False))

    def send(self, owner, kind):
        if not self.available or kind not in ("opened", "resolved"):
            return
        with closing(sqlite3.connect(self.database)) as conn:
            with conn:
                conn.execute("DELETE FROM google_push WHERE digest IN "
                             "(SELECT digest FROM sessions WHERE expires<=?)", (self.clock(),))
            targets = conn.execute(
                "SELECT digest,token FROM google_push JOIN sessions USING(digest) "
                "WHERE owner=? AND expires>?", (owner, self.clock())).fetchall()
            if not targets:
                return "no_devices"
            headers = {}
            try:
                self.credentials.before_request(self._authorize, "POST", self.url, headers)
            except Exception:
                LOG.warning("FCM authorization failed")
                return "failed"
            sent = 0
            for session, token in targets:
                # Logout, expiry or rotation may have happened during OAuth or a previous send.
                if not conn.execute(
                        "SELECT 1 FROM google_push JOIN sessions USING(digest) "
                        "WHERE digest=? AND token=? AND owner=? AND expires>?",
                        (session, token, owner, self.clock())).fetchone():
                    continue
                message = dict(token=token, data=dict(kind=kind, binding=_binding(session)),
                               android=dict(priority="HIGH", ttl="300s"))
                try:
                    response = requests.post(self.url, headers=headers, json=dict(message=message),
                                             timeout=5, allow_redirects=False)
                    if 200 <= response.status_code < 300:
                        sent += 1
                        continue
                    remove = _unregistered(response)
                except Exception:
                    LOG.warning("FCM delivery failed")
                    continue
                if remove:
                    with conn:
                        conn.execute("DELETE FROM google_push WHERE digest=? AND token=?", (session, token))
                else:
                    LOG.warning("FCM rejected delivery (HTTP %s)", response.status_code)
            return "accepted" if sent == len(targets) else "partial" if sent else "failed"


def install(app, config, database, account, digest, clock):
    with closing(sqlite3.connect(database)) as conn:
        # Other connections do not necessarily enable SQLite foreign keys.
        conn.executescript("""
        CREATE TABLE IF NOT EXISTS google_push (
            digest TEXT PRIMARY KEY NOT NULL, token TEXT UNIQUE NOT NULL);
        CREATE TRIGGER IF NOT EXISTS google_push_logout AFTER DELETE ON sessions
        BEGIN
            DELETE FROM google_push WHERE digest=OLD.digest;
        END;
        """)
        with conn:
            conn.execute("DELETE FROM google_push WHERE digest NOT IN "
                         "(SELECT digest FROM sessions WHERE expires>?)", (clock(),))
    dispatcher = Dispatcher(database, clock, _credentials(config))

    @app.route("/google/push", methods=["POST", "DELETE"])
    def push():
        with closing(sqlite3.connect(database)) as conn, conn:
            conn.execute("BEGIN IMMEDIATE")
            account(conn)
            session = digest()
            if request.method == "DELETE":
                conn.execute("DELETE FROM google_push WHERE digest=?", (session,))
            else:
                if not dispatcher.available:
                    abort(503)
                token = request.headers.get("X-Push-Token", "")
                if not re.fullmatch(r"[A-Za-z0-9_:.+/=-]{20,4096}", token):
                    abort(400)
                # Re-registering an installation also detaches its former session.
                conn.execute("INSERT OR REPLACE INTO google_push(digest,token) VALUES (?,?)",
                             (session, token))
        return "", 204

    return dispatcher
