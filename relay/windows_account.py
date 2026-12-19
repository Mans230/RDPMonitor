"""Outbound aggregate publisher. The Google session stays on the phone."""
import base64
import json
from pathlib import Path
import re
import secrets
import socket
import ssl
import sys
import time
import urllib.error
import urllib.request

import psutil

import backup_evidence
import extra_readings

ROOT = Path(__file__).resolve().parent
CREDENTIAL = ROOT / "publisher.dat"


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


class Connection:
    def __init__(self, secret, endpoint):
        self.secret = secret
        self.origin = endpoint["origin"]
        if not self.origin.startswith("https://"):
            raise ValueError("HTTPS required")
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        context.load_verify_locations(cadata=ssl.DER_cert_to_PEM_cert(base64.b64decode(endpoint["cert"])))
        self.http = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect(),
                                                  urllib.request.HTTPSHandler(context=context))

    def post(self, method, data=None, *, ticket=None, timeout=8):
        headers = {"Authorization": "Bearer " + self.secret, "Content-Type": "application/json"}
        if ticket is not None:
            headers["X-VM-Link"] = ticket
        raw = extra_readings.encode(data) if data is not None else b""
        req = urllib.request.Request(self.origin + "/google/" + method, data=raw, headers=headers)
        with self.http.open(req, timeout=timeout) as response:
            return json.loads(response.read(4096) or b"{}")


def sample(previous):
    ts = int(time.time())
    stamp = time.monotonic()
    counters = psutil.net_io_counters()
    down = up = None
    if previous and counters:
        elapsed = stamp-previous[0]
        old = previous[1]
        if (0 < elapsed <= 10 and counters.bytes_recv >= old.bytes_recv
                and counters.bytes_sent >= old.bytes_sent):
            down = (counters.bytes_recv-old.bytes_recv)/elapsed
            up = (counters.bytes_sent-old.bytes_sent)/elapsed
    ram = psutil.virtual_memory()
    disks = []
    for drive in psutil.disk_partitions():
        try:
            stats = psutil.disk_usage(drive.mountpoint)
            if stats.total:
                disks.append(dict(mount=drive.mountpoint[:64], total=stats.total, free=stats.free))
        except OSError:
            continue
    try:
        count = len(psutil.users())
    except (OSError, psutil.Error):
        count = None
    return dict(ts=ts, cpu=psutil.cpu_percent(), uptime=max(0, int(ts-psutil.boot_time())),
                total=ram.total, used=ram.total-ram.available, disks=disks[:32], down=down,
                up=up, count=count, backup=backup_evidence.read()), ((stamp, counters) if counters else None)


def publish(connection, ready=ROOT / "publication.ready", *, once=False, collector=None):
    previous = None
    psutil.cpu_percent()
    delay = 2
    while True:
        time.sleep(delay)
        try:
            data, previous = sample(previous)
            if collector is not None:
                collector.attach(data)
            try:
                connection.post("publish", data)
            except urllib.error.HTTPError as error:
                # Optional readings must not interrupt the ordinary heartbeat
                # during a relay upgrade. Never replay an ambiguous response.
                if error.code not in (400, 413) or "diagnostics" not in data:
                    raise
                error.close()
                connection.post("publish", {k: v for k, v in data.items() if k != "diagnostics"})
            # Only setup creates this file. LocalService cannot create files in the install directory.
            if ready is not None:
                try:
                    with ready.open("r+b") as signal:
                        signal.write(b"OK")
                except FileNotFoundError:
                    pass
                ready = None
            if once:
                return
            delay = 2
        except urllib.error.HTTPError as error:
            if once:
                raise
            if error.code == 401:
                return
            delay = min(delay * 2, 60)
        except (OSError, psutil.Error, ValueError):
            if once:
                raise
            delay = min(delay * 2, 60)


def saved_connection(path, endpoint):
    secret = path.read_text(encoding="ascii")
    if not re.fullmatch(r"[A-Za-z0-9_-]{43}", secret):
        raise ValueError("Invalid saved credential")
    return Connection(secret, endpoint)


def link(endpoint, ticket, path=CREDENTIAL, wait=time.sleep, report=print, clock=time.monotonic):
    """Run under the installer's exclusive lock. An ambiguous response must never lose a key."""
    pending = path.with_suffix(".pending")
    for saved in (path, pending):
        if not saved.exists():
            continue
        connection = saved_connection(saved, endpoint)
        try:
            result = connection.post("status", ticket=ticket)
        except urllib.error.HTTPError as error:
            if error.code != 410:
                raise
            # Only the relay can tell us this credential is no longer in use.
            saved.unlink()
            continue
        if result.get("id"):
            if saved == pending:
                pending.replace(path)
            report("  Existing connection verified. Repairing the publisher.")
            return
        if saved != pending or not result.get("pending"):
            raise ValueError("Invalid connection state")
        break
    else:
        connection = Connection(secrets.token_urlsafe(32), endpoint)
        # Persist before /start. A lost response or closed terminal can then be resumed.
        staging = pending.with_suffix(".new")
        staging.write_text(connection.secret, encoding="ascii")
        staging.replace(pending)
        result = connection.post("start", {"name": socket.gethostname()[:64], "ticket": ticket})
    code = result.get("code", "")
    if not re.fullmatch(r"[0-9]{6}", code):
        raise ValueError("Invalid response")
    deadline = clock() + min(600, int(result["expires_in"]))
    report("\n  RDPMonitor confirmation code    " + code + "\n")
    report("  Enter the six digits on the Add a VM screen. Keep this window open.")
    while (remaining := deadline - clock()) > 0:
        wait(min(2, remaining))
        try:
            status = connection.post("status", timeout=max(1, min(8, deadline - clock())))
        except urllib.error.HTTPError as error:
            if error.code == 410:
                pending.unlink()
            if error.code >= 500 or error.code == 429:
                continue
            raise
        except OSError:
            continue
        if status.get("id"):
            pending.replace(path)
            report("  Account confirmed. Starting the publisher.")
            return
    raise TimeoutError("Confirmation timed out")


def main():
    proc = psutil.Process()
    proc.cpu_affinity([0])
    proc.nice(psutil.BELOW_NORMAL_PRIORITY_CLASS)
    endpoint = json.loads((ROOT / "endpoint.json").read_text())
    if sys.argv[1:] == ["--publish"] and CREDENTIAL.exists():
        publish(saved_connection(CREDENTIAL, endpoint), collector=extra_readings.Collector().start())
        return 0
    if sys.argv[1:] == ["--unlink"]:
        for saved in (CREDENTIAL, CREDENTIAL.with_suffix(".pending")):
            if saved.exists():
                saved_connection(saved, endpoint).post("unlink")
                saved.unlink()
        return 0
    if len(sys.argv) == 4 and sys.argv[1] == "--link":
        link(endpoint, sys.argv[2], Path(sys.argv[3]) / CREDENTIAL.name)
        return 0
    return 2


if __name__ == "__main__":
    try:
        sys.exit(main())
    except urllib.error.HTTPError as error:
        message = {400: "Get a new command in the app.",
                   409: "This VM is paired or pairing with another account or session. Disconnect it first.",
                   410: "This command expired or was used. Get a new command in the app."}
        print(message.get(error.code, f"Windows could not link this VM (HTTP {error.code})."), file=sys.stderr)
        sys.exit(1)
    except (OSError, ValueError, KeyboardInterrupt):
        print("Setup interrupted. Check your connection and get a new command in the app.", file=sys.stderr)
        sys.exit(1)
