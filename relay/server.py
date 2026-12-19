"""Single-instance, latest-only relay. Terminate TLS at a trusted reverse proxy."""
import base64
from contextlib import closing
import hashlib
import os
import secrets
import sqlite3
import time

import cachecontrol
import requests
from flask import Flask, abort, g, jsonify, request
from google.auth.transport.requests import Request
from google.auth.exceptions import GoogleAuthError, TransportError
from google.oauth2.id_token import verify_oauth2_token
from cryptography.hazmat.primitives.serialization import load_der_public_key
from cryptography.hazmat.primitives.asymmetric.rsa import RSAPublicKey


def digest(value):
    return hashlib.sha256(value.encode()).hexdigest()


def create(db, desktop, phone, verify=verify_oauth2_token, clock=time.time):
    if not desktop or not phone or desktop == phone:
        raise ValueError("Configure distinct Google desktop and web audiences")
    app = Flask(__name__)
    app.config["MAX_CONTENT_LENGTH"] = 131072
    transport = Request(session=cachecontrol.CacheControl(requests.Session()))
    with closing(sqlite3.connect(db)) as conn:
        conn.executescript("""
        CREATE TABLE IF NOT EXISTS vm(id TEXT PRIMARY KEY, owner TEXT, name TEXT,
            secret TEXT UNIQUE, seen INTEGER DEFAULT 0);
        CREATE TABLE IF NOT EXISTS device(vm TEXT, fingerprint TEXT, pub TEXT,
            blocked INTEGER DEFAULT 0, packet TEXT, PRIMARY KEY(vm,fingerprint));
        """)

    @app.before_request
    def connect():
        g.db = sqlite3.connect(db, timeout=5)

    @app.teardown_request
    def close(error):
        if "db" in g:
            g.db.close()

    @app.after_request
    def private(response):
        response.headers["Cache-Control"] = "no-store"
        return response

    def bearer():
        kind, _, token = request.headers.get("Authorization", "").partition(" ")
        if kind != "Bearer" or not 1 <= len(token) <= 8192:
            abort(401)
        return token

    def subject(audience):
        token = bearer()
        try:
            claims = verify(token, transport, audience=audience)
        except TransportError:
            abort(503)
        except (ValueError, GoogleAuthError):
            abort(401)
        except Exception:
            abort(503)
        if not claims.get("sub") or claims.get("aud") != audience:
            abort(401)
        return claims["sub"]

    def publisher():
        row = g.db.execute("SELECT id FROM vm WHERE secret=?", (digest(bearer()),)).fetchone()
        if not row:
            abort(401)
        return row[0]

    def body():
        data = request.get_json()
        if not isinstance(data, dict):
            abort(400)
        return data

    @app.post("/v1/enroll")
    def enroll():
        owner = subject(desktop)
        name = body().get("name")
        if not isinstance(name, str) or not 1 <= len(name.strip()) <= 64 or not name.isprintable():
            abort(400)
        vm, secret = secrets.token_hex(16), secrets.token_urlsafe(32)
        with g.db:
            g.db.execute("INSERT INTO vm(id,owner,name,secret) VALUES(?,?,?,?)",
                         (vm, owner, name.strip(), digest(secret)))
        return jsonify(vm=vm, secret=secret)

    @app.post("/v1/discover")
    def discover():
        owner = subject(phone)
        pub = body().get("pub")
        if not isinstance(pub, str) or len(pub) > 1024:
            abort(400)
        try:
            raw = base64.b64decode(pub, validate=True)
            key = load_der_public_key(raw)
        except (ValueError, TypeError):
            abort(400)
        if not isinstance(key, RSAPublicKey) or key.key_size != 2048:
            abort(400)
        fp = hashlib.sha256(raw).hexdigest()
        result = []
        with g.db:
            g.db.execute("BEGIN IMMEDIATE")
            for vm, name, seen in g.db.execute("SELECT id,name,seen FROM vm WHERE owner=?", (owner,)):
                row = g.db.execute("SELECT blocked,packet FROM device WHERE vm=? AND fingerprint=?", (vm, fp)).fetchone()
                if not row:
                    if g.db.execute("SELECT count(*) FROM device WHERE vm=?", (vm,)).fetchone()[0] >= 32:
                        abort(429)
                    g.db.execute("INSERT INTO device(vm,fingerprint,pub) VALUES(?,?,?)", (vm, fp, pub))
                if not row or not row[0]:
                    result.append(dict(vm=vm, name=name, online=0 < seen and 0 <= clock()-seen <= 45,
                                       packet=row[1] if row else None))
        return jsonify(servers=result)

    @app.get("/v1/phones")
    def phones():
        vm = publisher()
        return jsonify(phones=dict(g.db.execute("SELECT fingerprint,pub FROM device WHERE vm=? AND blocked=0", (vm,))))

    @app.post("/v1/publish")
    def publish():
        vm = publisher()
        packets = body().get("packets")
        if not isinstance(packets, dict) or any(not isinstance(v,str) or len(v)>8192 for v in packets.values()):
            abort(400)
        with g.db:
            g.db.execute("UPDATE vm SET seen=? WHERE id=?", (int(clock()), vm))
            g.db.execute("UPDATE device SET packet=NULL WHERE vm=?", (vm,))
            for fp, value in packets.items():
                g.db.execute("UPDATE device SET packet=? WHERE vm=? AND fingerprint=? AND blocked=0",
                             (value, vm, fp))
        return jsonify(ok=True)

    @app.post("/v1/revoke")
    def revoke():
        vm = publisher()
        fp = body().get("fingerprint")
        if not isinstance(fp, str):
            abort(400)
        with g.db:
            g.db.execute("UPDATE device SET blocked=1,packet=NULL WHERE vm=? AND fingerprint=?", (vm, fp))
        return jsonify(ok=True)

    return app


if __name__ == "__main__":
    from waitress import serve
    serve(create("relay.db", os.environ["DESKTOP_CLIENT_ID"], os.environ["WEB_CLIENT_ID"]),
          host=os.environ.get("RELAY_BIND", "127.0.0.1"), port=8787, max_request_body_size=131072)
