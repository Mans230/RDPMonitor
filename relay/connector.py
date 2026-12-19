"""Run one connector per Windows user. No listening socket except OAuth loopback."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import time
from urllib.parse import urlsplit

from telemetry import sample, seal
import requests
from cryptography.hazmat.primitives import hashes, serialization as ser
from cryptography.hazmat.primitives.asymmetric import ec



def origin(value):
    u = urlsplit(value)
    if u.scheme != "https" or not u.hostname or u.username is not None or u.path not in ("", "/") or u.query or u.fragment:
        raise ValueError("Expected HTTPS origin")
    return "https://" + u.netloc


def call(url, token, endpoint, data=None):
    response = requests.request("GET" if data is None else "POST", origin(url)+"/v1/"+endpoint,
                                headers={"Authorization": "Bearer "+token}, json=data,
                                timeout=12, allow_redirects=False)
    if response.status_code != 200:
        raise requests.HTTPError(str(response.status_code))
    return response.json()


def main():
    import win32crypt
    from google_auth_oauthlib.flow import InstalledAppFlow
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["enroll", "run", "phones", "approve", "revoke"])
    parser.add_argument("--url")
    parser.add_argument("--client")
    parser.add_argument("--name")
    parser.add_argument("--fingerprint")
    args = parser.parse_args()
    path = Path(os.environ["LOCALAPPDATA"])/"RDPMonitorConnect"/"publisher.bin"

    def save():
        path.parent.mkdir(parents=True, exist_ok=True)
        tmp = path.with_suffix(".tmp")
        tmp.write_bytes(win32crypt.CryptProtectData(json.dumps(state).encode(), None, None, None, None, 1))
        tmp.replace(path)

    def load():
        return json.loads(win32crypt.CryptUnprotectData(path.read_bytes(), None, None, None, 1)[1])

    if args.action == "enroll":
        if path.exists() or not (args.url and args.client and args.name):
            parser.error("Enroll once with --url, --client and --name")
        url = origin(args.url)
        flow = InstalledAppFlow.from_client_secrets_file(args.client, scopes=["openid"], autogenerate_code_verifier=True)
        creds = flow.run_local_server(host="127.0.0.1", port=0, timeout_seconds=180)
        state = call(url, creds.id_token, "enroll", {"name": args.name})
        signing = ec.generate_private_key(ec.SECP256R1())
        state.update(url=url, approved=[], signing=signing.private_bytes(
            ser.Encoding.PEM, ser.PrivateFormat.PKCS8, ser.NoEncryption()).decode())
        save()
    state = load()
    signing = ser.load_pem_private_key(state["signing"].encode(), password=None)
    public = signing.public_key().public_bytes(ser.Encoding.DER, ser.PublicFormat.SubjectPublicKeyInfo)
    print("VM verification code:", hashlib.sha256(public).hexdigest()[:24], flush=True)

    def api(endpoint, data=None):
        return call(state["url"], state["secret"], endpoint, data)

    if args.action == "enroll":
        return
    if args.action == "run":
        while True:
            try:
                current = load()
                if current["vm"] != state["vm"]:
                    raise SystemExit("VM identity changed. Restart the connector.")
                data = sample()
                packets = {}
                for fp, encoded in api("phones")["phones"].items():
                    if fp in current["approved"]:
                        pub = base64.b64decode(encoded, validate=True)
                        if hashlib.sha256(pub).hexdigest() == fp:
                            packets[fp] = seal(state["vm"], pub, signing, data)
                api("publish", {"packets": packets})
            except (requests.RequestException, OSError, ValueError, KeyError) as error:
                print("Publish failed:", type(error).__name__, flush=True)
            time.sleep(10)
    phones = api("phones")["phones"]
    if args.action == "phones":
        for fp in phones:
            print(fp, "approved" if fp in state["approved"] else "pending")
        return
    fp = args.fingerprint
    if fp not in phones:
        parser.error("Provide the full phone fingerprint from phones")
    if args.action == "approve":
        if fp not in state["approved"]:
            state["approved"].append(fp)
        save()
    else:
        state["approved"] = [x for x in state["approved"] if x != fp]
        save()
        api("revoke", {"fingerprint": fp})


if __name__ == "__main__":
    main()