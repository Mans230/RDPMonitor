"""Exercise the suite's real one-use handshake without a listener or a live owner."""
import json
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "webconsole"))
from mobile_pairing import Pairings, READ_PATHS  # noqa: E402


def main():
    origin = "https://node.example.ts.net"
    peer = "test-client"
    handoffs = Pairings()
    first = True
    confirmation = None
    # .NET Framework may prefix redirected input with a UTF-8 BOM on CI.
    for line in sys.stdin.buffer:
        request = json.loads(line)
        path, body = request["path"], request["body"]
        assert request["origin"] == origin
        if path == "/api/mobile/v1/pairings":
            result = handoffs.begin(body, peer, origin)
            pending = result["authorization_url"].split("request=")[-1]
            assert handoffs.describe(pending, peer, origin)["scope"] == "administration"
            result["test_callback"] = handoffs.consent(
                pending, peer, origin, "owner", "passkey:test", True)["redirect_uri"]
        elif path == "/api/mobile/v1/code/start":
            result = handoffs.start_code(body, peer, origin)
            confirmation = result["confirmation_code"]
        elif path == "/api/mobile/v1/code/status":
            if not first:
                handoffs.approve_code({"confirmation_code": confirmation}, origin, "owner", "passkey:test")
            first = False
            result = handoffs.code_status(body, peer, origin)
        elif path == "/api/mobile/v1/exchange":
            actor, credential, scope = handoffs.exchange(body, peer, origin)
            assert actor == "owner" and credential == "passkey:test" and scope in ("monitoring:read", "administration")
            assert {"/api/stats", "/api/bandwidth/usage"} <= READ_PATHS
            result = {"ok": True, "actor": actor, "scope": scope, "csrf": "c" * 32, "idle_timeout_seconds": 1800}
        else:
            raise AssertionError("Unexpected endpoint")
        print(json.dumps(result), flush=True)


if __name__ == "__main__":
    main()
