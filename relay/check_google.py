"""Verify the deployed public TLS route without logging in or creating any live session."""
from pathlib import Path
import base64
import json
import ssl
import urllib.error
import urllib.request


def main():
    assets = Path(__file__).resolve().parent/".local"/"google-assets"
    endpoint = json.loads((assets/"endpoint.json").read_text())
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.load_verify_locations(cadata=ssl.DER_cert_to_PEM_cert(base64.b64decode(endpoint["cert"])))
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), urllib.request.HTTPSHandler(context=context))
    for path, method, expected in (("/google/challenge", "POST", 200), ("/google/login", "POST", 401),
                                   ("/google/overview", "GET", 401), ("/v1/reading", "GET", 404),
                                   ("/api/stats", "GET", 404), ("/google/machines","GET",401),
                                   ("/google/health","GET",401), ("/google/ack","POST",401),
                                   ("/google/snooze","POST",401), ("/google/team","GET",401),
                                   ("/google/policy","GET",401), ("/google/tools","POST",401),
                                   ("/google/planner","GET",401),
                                   ("/google/push","POST",401), ("/google/push","DELETE",401),
                                   ("/google/invite","POST",401), ("/google/windows.zip","GET",404),
                                   ("/google/start","POST",401), ("/google/status","POST",401),
                                   ("/google/claim","POST",401), ("/google/publish","POST",401),
                                   ("/google/unlink","POST",401), ("/google/logout","POST",401)):
        request = urllib.request.Request(endpoint["origin"]+path, method=method)
        try:
            with opener.open(request, timeout=8) as response:
                status = response.status
                if path == "/google/challenge" and len(json.load(response)["nonce"]) != 43:
                    raise ValueError("Invalid login challenge")
        except urllib.error.HTTPError as error:
            status = error.code
        if status != expected:
            raise ValueError(f"{path} expected {expected}, received {status}")
        print(path, status)


if __name__ == "__main__":
    main()
