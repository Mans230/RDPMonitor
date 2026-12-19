"""Windows owner selection and public-only Android endpoint assets."""
import argparse
import base64
from contextlib import closing
from datetime import datetime, timedelta, timezone
import ipaddress
import json
from pathlib import Path
import secrets
import sqlite3

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization as ser
from cryptography.hazmat.primitives.asymmetric import ec

HERE = Path(__file__).resolve().parent
DATA = HERE / ".local"


def owner_for(client):
    if client:
        from google_auth_oauthlib.flow import InstalledAppFlow
        from google.oauth2.id_token import verify_oauth2_token
        from google.auth.transport.requests import Request
        flow = InstalledAppFlow.from_client_secrets_file(client, scopes=["openid", "https://www.googleapis.com/auth/userinfo.email"],
                                                       autogenerate_code_verifier=True)
        nonce = secrets.token_urlsafe(32)
        creds = flow.run_local_server(host="127.0.0.1", port=0, timeout_seconds=180, nonce=nonce)
        claims = verify_oauth2_token(creds.id_token, Request(), audience=flow.client_config["client_id"])
        if claims.get("nonce") != nonce or claims.get("email_verified") is not True:
            raise ValueError("Google account verification failed")
        return claims["sub"]
    with closing(sqlite3.connect((DATA / "preview.db").as_uri() + "?mode=ro", uri=True)) as db:
        row = db.execute("SELECT owner FROM vm WHERE id='local'").fetchone()
        if not row or not row[0]:
            raise ValueError("No verified owner. Use --client with a Google Desktop OAuth file.")
        return row[0]


def prepare(root, client):
    config = root / "google.json"
    if config.exists():
        raise ValueError("Already provisioned")
    address = json.loads((DATA / "direct-assets/direct.json").read_text())["url"].split("/")[2].split(":")[0]
    ip = ipaddress.IPv4Address(address)
    properties = (HERE.parent / "android/gradle.properties").read_text().splitlines()
    audience = next(line.split("=", 1)[1].strip() for line in properties if line.startswith("googleWebClientId="))
    owner = owner_for(client)
    if not owner.isdigit() or not audience.endswith(".apps.googleusercontent.com"):
        raise ValueError("Invalid owner or audience")
    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, str(ip))])
    now = datetime.now(timezone.utc)
    cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
            .public_key(key.public_key()).serial_number(x509.random_serial_number())
            .not_valid_before(now-timedelta(minutes=10)).not_valid_after(now+timedelta(days=1095))
            .add_extension(x509.SubjectAlternativeName([x509.IPAddress(ip)]), False)
            .add_extension(x509.BasicConstraints(ca=False, path_length=None), True)
            .sign(key, hashes.SHA256()))
    (root/"google.key").write_bytes(key.private_bytes(ser.Encoding.PEM, ser.PrivateFormat.PKCS8, ser.NoEncryption()))
    (root/"google.pem").write_bytes(cert.public_bytes(ser.Encoding.PEM))
    assets = DATA / "google-assets"
    assets.mkdir(exist_ok=True)
    (assets/"endpoint.json").write_text(json.dumps(dict(origin=f"https://{ip}:18443",
        cert=base64.b64encode(cert.public_bytes(ser.Encoding.DER)).decode())))
    proxy = secrets.token_urlsafe(32)
    (root/"GoogleCaddyfile").write_text(f"""{{
    admin off
    persist_config off
    auto_https off
    servers {{
        protocols h1 h2
        max_header_size 12KB
        timeouts {{
            read_header 5s
            read_body 8s
            idle 30s
        }}
    }}
}}
https://{ip}:18443 {{
    bind {ip}
    tls google.pem google.key
    encode gzip
    header Cache-Control "no-store"
    @monitor path /google/challenge /google/login /google/overview /google/logout /google/machines /google/invite /google/windows.zip /google/start /google/status /google/claim /google/publish /google/unlink /google/health /google/ack /google/push /google/snooze /google/policy /google/team /google/tools /google/planner
    handle @monitor {{
        request_body {{
            max_size 16384
        }}
        reverse_proxy 127.0.0.1:18444 {{
            header_up X-Monitor-Proxy {proxy}
            header_up -Cookie
        }}
    }}
    handle {{
        respond 404
    }}
}}
""")
    config.write_text(json.dumps(dict(owner=owner, audience=audience, proxy=proxy)))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", type=Path, required=True)
    parser.add_argument("--client", help="Optionally sign in on Windows instead of migrating the verified owner")
    args = parser.parse_args()
    prepare(args.root, args.client)
