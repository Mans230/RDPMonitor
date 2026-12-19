"""On-VM smoke test. Never log the bearer value or store a copy in test results."""
import base64
import hashlib
import json
from pathlib import Path
import re
import ssl
import time
from urllib.request import build_opener, HTTPSHandler, ProxyHandler, Request, HTTPRedirectHandler
from urllib.error import HTTPError

from cryptography.hazmat.primitives import hashes, serialization as ser
from cryptography.hazmat.primitives.asymmetric import ec


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def verify():
    root = Path("C:/ProgramData/RDPMonitorDirect")
    assets = json.loads((Path(__file__).parent/".local/direct-assets/direct.json").read_text())
    assert hashlib.sha256((root/"phone.der").read_bytes()).hexdigest() == assets["phone"]
    ctx = ssl.create_default_context(cadata=base64.b64decode(assets["cert"]))
    client = build_opener(ProxyHandler({}), HTTPSHandler(context=ctx), NoRedirect())
    secret = re.search(r'Bearer ([a-zA-Z0-9_-]+)', (root/"Caddyfile").read_text()).group(1)
    url = assets["url"]
    def fetch(path, token, method="GET"):
        headers = {"Authorization":"Bearer "+token} if token else {}
        try:
            with client.open(Request(path, headers=headers, method=method), timeout=5) as response:
                return response.status, response.read(8193)
        except HTTPError as exc:
            return exc.code, b""
    for endpoint, token, method in [(url,None,"GET"), (url,"invalid","GET"),
                                     (url,secret,"POST"), (url.replace("/v1/reading","/Caddyfile"),secret,"GET")]:
        assert fetch(endpoint,token,method)[0] == 404
    previous = None
    for _ in range(2):
        status, packet = fetch(url,secret)
        assert status == 200 and 0 < len(packet) < 8193
        public, body, signature = [base64.b64decode(x, validate=True) for x in packet.split(b".")]
        assert hashlib.sha256(public).hexdigest()[:24] == assets["signing"]
        ser.load_der_public_key(public).verify(signature,b"direct"+body,ec.ECDSA(hashes.SHA256()))
        assert time.time()-(root/"public/reading.txt").stat().st_mtime < 30
        if previous is None:
            previous = packet
            time.sleep(12)
        else:
            assert previous != packet
    print("HTTPS matched, four unauthorized or invalid requests denied, two fresh signed packets verified.")


if __name__ == "__main__":
    verify()