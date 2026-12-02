"""Open or check the installed server's private phone pairing screen."""
import argparse
import json
import os
from pathlib import Path
import socket
import ssl
import subprocess
from urllib.parse import urlsplit
import urllib.error
import urllib.request
import webbrowser

from private_panel import validated_url


class DirectHttpsOnly(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def _serve_port_hint(url):
    if os.name != "nt":
        return None
    executable = Path(os.environ.get("ProgramFiles", r"C:\Program Files")) / "Tailscale" / "tailscale.exe"
    try:
        probe = subprocess.run([executable, "serve", "status", "--json"], capture_output=True,
                               timeout=3, check=True, creationflags=subprocess.CREATE_NO_WINDOW)
        web = json.loads(probe.stdout).get("Web")
        if not isinstance(web, dict):
            return None
        host = urlsplit(url).hostname
        ports = []
        for address, rule in web.items():
            name, _, port = address.rpartition(":")
            if name.lower() == host and port.isascii() and port.isdecimal() and len(port) <= 5 \
                    and 1 <= int(port) <= 65535 and isinstance(rule, dict) and (rule.get("Handlers") or {}).get("/"):
                ports.append(int(port))
        if ports and 443 not in ports:
            values = ", ".join(map(str, sorted(set(ports))))
            return f"Tailscale Serve has a route on port {values}. Android pairing requires private HTTPS on port 443."
    except (OSError, ValueError, AttributeError, subprocess.SubprocessError):
        return None
    return None


def bridge_status(state_path):
    try:
        state = json.loads(state_path.read_text(encoding="utf-8-sig"))
    except (OSError, ValueError):
        return None, "Private server configuration could not be read."
    url = validated_url(state)
    if not url:
        return None, "Configure the exact private HTTPS Tailscale Serve address and Passkeys."
    if state.get("mobile_pairing_enabled") is not True:
        # There is no panel UI for this capability, so name the exact setting.
        return None, 'Enable mobile pairing ("mobile_pairing_enabled": true in webconsole/webconsole_state.json), then restart the panel.'
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), DirectHttpsOnly())
    try:
        with opener.open(url + "health", timeout=5) as reply:
            raw = reply.read(8193)
            if reply.status != 200 or len(raw) > 8192:
                return None, "The private panel returned an invalid health response."
            health = json.loads(raw)
    except urllib.error.HTTPError as error:
        status = error.code
        error.close()
        hint = _serve_port_hint(url)
        return None, hint or f"The private panel health check returned HTTP {status}. Check the Tailscale Serve setup."
    except (urllib.error.URLError, OSError) as error:
        reason = getattr(error, "reason", error)
        if isinstance(reason, ssl.SSLError):
            hint = _serve_port_hint(url)
            if hint:
                return None, hint
            if isinstance(reason, ssl.SSLCertVerificationError):
                return None, "The private HTTPS certificate could not be verified. Check the hostname and Windows clock."
            return None, "Private HTTPS could not complete its TLS handshake. Check the Tailscale Serve route on port 443."
        if isinstance(reason, socket.gaierror):
            return None, "The private hostname did not resolve. Check Tailscale and MagicDNS."
        return None, "The private HTTPS panel is unreachable. Check Tailscale Serve and the Windows panel service."
    except ValueError:
        return None, "The private panel returned an invalid health response."
    if not isinstance(health, dict) or health.get("ok") is not True or health.get("auth") != "passkey":
        return None, "The private panel did not report healthy Passkey access."
    if health.get("mobile_pairing") is not True:
        return None, "The running panel has mobile pairing disabled. Check that it loaded the new settings."
    if health.get("mobile_code_pairing") is not True:
        return None, "Private HTTPS and mobile pairing are ready. Update the server to enable short-code pairing."
    return url, "Private HTTPS and mobile code pairing are ready."


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="check the bridge without opening a browser")
    args = parser.parse_args(argv)
    state_path = Path(__file__).resolve().parent / "webconsole" / "webconsole_state.json"
    url, message = bridge_status(state_path)
    print(message)
    if url is None:
        return 1
    if not args.check and not webbrowser.open(url + "mobile/pair-phone"):
        print("The browser could not be opened.")
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
