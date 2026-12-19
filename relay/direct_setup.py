"""Generate a private, per-device update from an already approved preview phone."""
import argparse
import base64
import hashlib
import ipaddress
import json
from pathlib import Path
import secrets
import sqlite3
from datetime import datetime, timedelta, timezone

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization as ser
from cryptography.hazmat.primitives.asymmetric import ec, padding
from local import DB, DATA


def provision(root, address, fingerprint):
    ip = ipaddress.IPv4Address(address)
    if (root/"Caddyfile").exists():
        raise SystemExit("Existing deployment: keep the current keys and build assets.")
    conn = sqlite3.connect(DB.as_uri()+"?mode=ro", uri=True)
    try:
        row = conn.execute("""SELECT pub FROM device WHERE vm='local' AND blocked=0
                            AND packet IS NOT NULL AND fingerprint=?""", (fingerprint,)).fetchone()
    finally:
        conn.close()
    if not row:
        raise SystemExit("No active approval for this phone")
    pub = base64.b64decode(row[0], validate=True)
    if hashlib.sha256(pub).hexdigest() != fingerprint:
        raise SystemExit("Invalid phone key")
    secret = secrets.token_urlsafe(32)
    envelope = ser.load_der_public_key(pub).encrypt(secret.encode(), padding.OAEP(
        mgf=padding.MGF1(hashes.SHA1()), algorithm=hashes.SHA256(), label=None))
    tls = ec.generate_private_key(ec.SECP256R1())
    signing = ec.generate_private_key(ec.SECP256R1())
    for name, key in (("tls",tls), ("signing",signing)):
        (root/(name+".key")).write_bytes(key.private_bytes(ser.Encoding.PEM,ser.PrivateFormat.PKCS8,ser.NoEncryption()))
    subject = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, str(ip))])
    now = datetime.now(timezone.utc)
    cert = (x509.CertificateBuilder().subject_name(subject).issuer_name(subject)
            .public_key(tls.public_key()).serial_number(x509.random_serial_number())
            .not_valid_before(now-timedelta(minutes=10)).not_valid_after(now+timedelta(days=1095))
            .add_extension(x509.SubjectAlternativeName([x509.IPAddress(ip)]),False)
            .add_extension(x509.BasicConstraints(ca=False,path_length=None),True)
            .sign(tls,hashes.SHA256()))
    (root/"tls.pem").write_bytes(cert.public_bytes(ser.Encoding.PEM))
    (root/"phone.der").write_bytes(pub)
    signing_pub = signing.public_key().public_bytes(ser.Encoding.DER,ser.PublicFormat.SubjectPublicKeyInfo)
    assets = DATA/"direct-assets"
    assets.mkdir(exist_ok=True)
    (assets/"direct.json").write_text(json.dumps(dict(
        url=f"https://{ip}:18443/v1/reading", phone=fingerprint,
        signing=hashlib.sha256(signing_pub).hexdigest()[:24],
        wrapped=base64.b64encode(envelope).decode(),
        cert=base64.b64encode(cert.public_bytes(ser.Encoding.DER)).decode())))
    (root/"Caddyfile").write_text(f"""{{ 
    admin off
    persist_config off
    auto_https off
    servers {{
        protocols h1 h2
        max_header_size 8KB
        timeouts {{
            read_header 5s
            idle 30s
        }}
    }}
}}
https://{ip}:18443 {{
    bind {ip}
    tls tls.pem tls.key
    header Cache-Control "no-store"
    @approved {{
        method GET
        path /v1/reading
        header Authorization "Bearer {secret}"
    }}
    handle @approved {{
        root * ./public
        rewrite * /reading.txt
        file_server
    }}
    handle {{
        respond 404
    }}
}}
""")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("address")
    parser.add_argument("fingerprint")
    opts = parser.parse_args()
    provision(Path("C:/ProgramData/RDPMonitorDirect"), opts.address, opts.fingerprint)