"""Loopback-only preview. Windows operator authorizes a Google account and phone."""
import argparse
import base64
from contextlib import closing
from datetime import datetime, timedelta, timezone
import hashlib
import json
from pathlib import Path
import secrets
import sqlite3
import time
from queue import Queue
from threading import Thread

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization as ser
from cryptography.hazmat.primitives.asymmetric import ec
from google.oauth2.id_token import verify_oauth2_token
from werkzeug.serving import make_server
import win32crypt

from connector import sample, seal
from server import create

ROOT = Path(__file__).resolve().parent
DATA = ROOT/".local"
DB = DATA/"preview.db"
CERT = DATA/"debug-res/raw/relay_local.pem"


def private_key(label):
    path = DATA/(label+".bin")
    if not path.exists():
        key = ec.generate_private_key(ec.SECP256R1())
        raw = key.private_bytes(ser.Encoding.PEM, ser.PrivateFormat.PKCS8, ser.NoEncryption())
        path.write_bytes(win32crypt.CryptProtectData(raw, None, None, None, None, 1))
    return ser.load_pem_private_key(win32crypt.CryptUnprotectData(path.read_bytes(), None, None, None, 1)[1], None)


def prepare():
    CERT.parent.mkdir(parents=True, exist_ok=True)
    key = private_key("tls")
    if not CERT.exists():
        name = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, "localhost")])
        now = datetime.now(timezone.utc)
        cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
                .public_key(key.public_key()).serial_number(x509.random_serial_number())
                .not_valid_before(now-timedelta(minutes=1)).not_valid_after(now+timedelta(days=365))
                .add_extension(x509.SubjectAlternativeName([x509.DNSName("localhost")]), False)
                .add_extension(x509.BasicConstraints(ca=True, path_length=0), True)
                .sign(key, hashes.SHA256()))
        CERT.write_bytes(cert.public_bytes(ser.Encoding.PEM))
    xml = DATA/"debug-res/xml/network_security_config.xml"
    xml.parent.mkdir(parents=True, exist_ok=True)
    xml.write_text("""<network-security-config>
    <base-config cleartextTrafficPermitted="false"><trust-anchors><certificates src="system"/></trust-anchors></base-config>
    <domain-config cleartextTrafficPermitted="false"><domain includeSubdomains="false">localhost</domain>
        <trust-anchors><certificates src="@raw/relay_local"/></trust-anchors>
    </domain-config>
</network-security-config>""")
    return key


def preview(email, audience, verify=verify_oauth2_token):
    def authorize(token, transport, audience):
        claims = verify(token, transport, audience=audience)
        if (claims.get("email_verified") is not True or claims.get("email", "").casefold() != email.casefold()
                or claims.get("aud") != audience or not claims.get("sub")):
            raise ValueError("Account mismatch")
        with closing(sqlite3.connect(DB)) as db, db:
            db.execute("INSERT OR IGNORE INTO vm(id,owner,name,secret) VALUES('local',?,?,?)",
                       (claims["sub"], "Local Windows VM", secrets.token_hex(32)))
            if db.execute("SELECT owner FROM vm WHERE id='local'").fetchone()[0] != claims["sub"]:
                raise ValueError("Account changed")
        return claims

    app = create(DB, "disabled", audience, verify=authorize)
    @app.before_request
    def only_discovery():
        from flask import request, abort
        if request.endpoint != "discover":
            abort(404)
    return app


def tls_context(tls):
    import ssl
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    pem = DATA/"temporary-tls.pem"
    try:
        pem.write_bytes(tls.private_bytes(ser.Encoding.PEM, ser.PrivateFormat.PKCS8, ser.NoEncryption()))
        context.load_cert_chain(CERT, pem)
    finally:
        pem.unlink(missing_ok=True)
    return context


def prompt_approvals(pending, accepted):
    while True:
        fp = pending.get()
        try:
            answer = input("Does this match your phone? "+fp+" [type yes] ")
        except EOFError:
            return
        if answer.strip() == "yes":
            accepted.put(fp)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["prepare", "run"])
    parser.add_argument("--email")
    args = parser.parse_args()
    tls = prepare()
    if args.action == "prepare":
        return
    if not args.email or "@" not in args.email:
        parser.error("Use --email with your Google account")
    audience = next(line.split("=", 1)[1].strip() for line in
                    (ROOT.parent/"android/gradle.properties").read_text().splitlines()
                    if line.startswith("googleWebClientId="))
    app = preview(args.email, audience)
    with closing(sqlite3.connect(DB)) as db, db:
        db.execute("UPDATE device SET packet=NULL")
        db.execute("UPDATE vm SET seen=0")
    context = tls_context(tls)
    signing = private_key("signing")
    public = signing.public_key().public_bytes(ser.Encoding.DER, ser.PublicFormat.SubjectPublicKeyInfo)
    print("VM verification code:", hashlib.sha256(public).hexdigest()[:24], flush=True)
    approved, asked = set(), set()
    # Keep accepting HTTPS retries and publishing while the operator compares fingerprints.
    pending, accepted = Queue(), Queue()
    Thread(target=prompt_approvals, args=(pending, accepted), daemon=True).start()
    with make_server("127.0.0.1", 8788, app, ssl_context=context, threaded=True) as server:
        server.timeout = 1
        due = 0
        print("Listening on https://localhost:8788. Ctrl+C ends all approvals.", flush=True)
        while True:
            server.handle_request()
            if time.monotonic() < due and accepted.empty():
                continue
            with closing(sqlite3.connect(DB)) as db:
                phones = dict(db.execute("SELECT fingerprint,pub FROM device WHERE vm='local'"))
                for fp in phones.keys()-asked:
                    asked.add(fp)
                    pending.put(fp)
                while not accepted.empty():
                    approved.add(accepted.get_nowait())
                data = sample()
                with db:
                    db.execute("UPDATE vm SET seen=? WHERE id='local'", (data["ts"],))
                    db.execute("UPDATE device SET packet=NULL")
                    for fp in approved & phones.keys():
                        pub = base64.b64decode(phones[fp], validate=True)
                        if hashlib.sha256(pub).hexdigest() == fp:
                            db.execute("UPDATE device SET packet=? WHERE fingerprint=?",
                                       (seal("local", pub, signing, data),fp))
            due = time.monotonic()+10


if __name__ == "__main__":
    main()
