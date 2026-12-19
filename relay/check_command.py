"""Isolated Windows setup. Optional disposable, manually triggered Local Service task."""
import argparse
import base64
from datetime import datetime, timedelta, timezone
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import re
import ssl
import subprocess
from tempfile import TemporaryDirectory
from threading import Thread
import zipfile

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization as ser
from cryptography.hazmat.primitives.asymmetric import ec
from werkzeug.serving import make_server

from google_monitor import create

HERE = Path(__file__).resolve().parent

FIXTURE_SCHEDULER = r"""
function Test-MonitorHost {return $false}
function Stop-AccountTask {}
function Test-AccountRunning {return $true}
function Start-AccountTask {
    if ($action.WorkingDirectory -ne $root -or $action.Arguments -ne '-B windows_account.py --publish' -or
        $action.Execute -ne "$root\runtime\python.exe") {throw 'Wrong task action'}
    if (Test-Path -LiteralPath "$root\fail-once") {
        Remove-Item -LiteralPath "$root\fail-once"
        throw 'Simulated publisher start failure'
    }
    Push-Location -LiteralPath $root
    try {
        & $action.Execute -B -c "import windows_account as w; w.publish(w.saved_connection(w.CREDENTIAL,w.json.loads((w.ROOT/'endpoint.json').read_text())),once=True)"
        if ($LASTEXITCODE) {throw 'Fixture publisher failed'}
        if (Test-Path -LiteralPath "$root\runtime\original") {
            [IO.File]::WriteAllText("$root\resumed", "ok")
        }
    } finally {Pop-Location}
}
"""


# Exercise the packaged Python process and ACLs. The disposable task has no
# boot trigger, no restart policy, a unique name and a one-minute hard limit.
SERVICE_FIXTURE = r"""
function Test-MonitorHost {return $false}
function Stop-AccountTask {}
function Test-AccountRunning {return $true}
function Start-AccountTask {
    $name = 'RDPMonitor-Fixture-' + [guid]::NewGuid().ToString('N')
    if ($action.WorkingDirectory -ne $root -or $action.Execute -ne "$root\runtime\python.exe" -or
        $action.Arguments -ne '-B windows_account.py --publish') {throw 'Wrong task action'}
    $options = New-ScheduledTaskSettingsSet -ExecutionTimeLimit (New-TimeSpan -Minutes 1) -Priority 7
    $registered = Register-ScheduledTask -TaskPath '\' -TaskName $name -Action $action -Principal $principal -Settings $options
    try {
        Start-ScheduledTask -InputObject $registered
        for ($i = 0; $i -lt 60; $i++) {
            Start-Sleep -Milliseconds 500
            if ((Get-Item -LiteralPath $ready).Length -eq 2 -and
                (Get-ScheduledTask -TaskPath '\' -TaskName $name).State -eq 'Running') {
                Write-Output 'Local Service published and signalled readiness.'
                return
            }
        }
        throw 'Local Service never confirmed a publication.'
    } finally {
        Stop-ScheduledTask -InputObject $registered
        Unregister-ScheduledTask -InputObject $registered -Confirm:$false
    }
}
"""


def fixture_installer(source, local_service=False):
    start = source.index("# Real scheduler operations.")
    end = source.index("# End scheduler operations.")
    setup = source[:start] + FIXTURE_SCHEDULER + source[end:]
    setup = setup.replace("$env:ProgramFiles", "$env:TEMP")
    if ("ProgramFiles" in setup or "$root = Join-Path $env:TEMP 'RDPMonitor Account'" not in setup
            or re.search(r"(?i)\b(?:register|unregister|get|stop|start|set)-scheduledtask", setup)):
        raise ValueError("Unsafe loopback installer")
    if local_service:
        setup = setup.replace(FIXTURE_SCHEDULER, SERVICE_FIXTURE)
    return setup


def check(tmp, local_service=False, package=None):
    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, "127.0.0.1")])
    now = datetime.now(timezone.utc)
    cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
            .public_key(key.public_key()).serial_number(1)
            .not_valid_before(now-timedelta(minutes=2)).not_valid_after(now+timedelta(days=1))
            .add_extension(x509.SubjectAlternativeName([x509.IPAddress(ipaddress.IPv4Address("127.0.0.1"))]), False)
            .add_extension(x509.BasicConstraints(ca=False, path_length=None), True).sign(key,hashes.SHA256()))
    (tmp/"key").write_bytes(key.private_bytes(ser.Encoding.PEM,ser.PrivateFormat.PKCS8,ser.NoEncryption()))
    (tmp/"cert").write_bytes(cert.public_bytes(ser.Encoding.PEM))
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.load_cert_chain(tmp/"cert",tmp/"key")
    encoded = base64.b64encode(cert.public_bytes(ser.Encoding.DER)).decode()
    origin = "https://127.0.0.1:18443"
    archive = tmp/"test.zip"
    with zipfile.ZipFile(package or HERE/".local/windows.zip") as original, zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED) as out:
        for item in original.namelist():
            if item in ("install-account.ps1", "windows_account.py") and original.read(item) != (HERE/item).read_bytes():
                raise ValueError(f"Rebuild windows.zip before testing changes to {item}")
            if item == "endpoint.json":
                out.writestr(item,json.dumps(dict(origin=origin,cert=encoded)))
            elif item == "install-account.ps1":
                out.writestr(item, fixture_installer(original.read(item).decode("utf-8"), local_service))
            else:
                out.writestr(item, original.read(item))
    sha = hashlib.sha256(archive.read_bytes()).hexdigest()
    config = dict(owner="fixture",proxy="local",audience="mock",archive=archive,installer_sha256=sha)
    def verify(token, fetch, audience):
        return dict(nonce=nonce, sub="fixture", aud=audience, email_verified=True, iss="https://accounts.google.com")
    app = create(config,tmp/"sessions.db",lambda view=None:None,verify=verify)
    def proxy(environ, start_response):
        environ["HTTP_X_MONITOR_PROXY"] = "local"
        return app(environ, start_response)
    client = app.test_client()
    headers = {"X-Monitor-Proxy":"local"}
    nonce = client.post("/google/challenge", headers=headers).json["nonce"]
    login = client.post("/google/login", headers={**headers, "Authorization":"Bearer fixture","X-Login-Nonce":nonce})
    headers["Authorization"] = "Bearer " + login.json["session"]
    invite = client.post("/google/invite", headers=headers).json
    source = (HERE.parent/"android/app/src/main/java/io/github/mans230/rdpmonitor/AddMachine.kt").read_text(encoding="utf-8")
    cmd = re.search('return """(powershell.exe .*)""".trim',source).group(1).replace("$"+chr(123)+"'$'}","$")
    lines = "','".join(encoded[i:i+64] for i in range(0,len(encoded),64))
    cmd = cmd.replace("$lines", lines).replace("$origin",origin).replace("$sha256",sha)
    server = make_server("127.0.0.1",18443,proxy,ssl_context=tls)
    Thread(target=server.serve_forever,daemon=True).start()
    def install(ticket, linked=None, expect_failure=False):
        env = dict(os.environ, TEMP=str(tmp), TMP=str(tmp))
        with subprocess.Popen("cmd.exe /d /c "+cmd.replace("$ticket", ticket), stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                              env=env, cwd=tmp, text=True) as proc:
            confirmed = False
            for line in proc.stdout:
                code = re.search(r"confirmation code\s+([0-9]{6})",line)
                if code:
                    assert not linked, "Repair unexpectedly requested another confirmation"
                    result = client.post("/google/claim",headers={**headers,"X-VM-Link":code.group(1)})
                    assert result.status_code == 200
                    linked = result.json["id"]
                elif "linked and publishing" in line:
                    confirmed = True
                elif "ticket" not in line.lower():
                    print(line.replace(ticket, "[redacted]").rstrip()[:150])
            if expect_failure:
                assert proc.wait() != 0 and not confirmed
                return
            assert proc.wait() == 0 and linked and confirmed
            return linked
    try:
        linked = install(invite["ticket"])
        root = tmp / "RDPMonitor Account"
        credential = (root / "publisher.dat").read_bytes()
        if not local_service:
            (root / "runtime/original").touch()
            (root / "fail-once").touch()
            scripts = [root / "windows_account.py", root / "install-account.ps1"]
            for script in scripts:
                script.write_bytes(script.read_bytes() + b"\n# original\n")
            saved = [script.read_bytes() for script in scripts]
            install(client.post("/google/invite", headers=headers).json["ticket"], linked, expect_failure=True)
            assert (root / "resumed").read_text() == "ok"
            assert saved == [script.read_bytes() for script in scripts]
            assert (root / "publisher.dat").read_bytes() == credential
            print("PASS: failed repair restored runtime, scripts and publishing")
        (root / "windows_account.py").write_text("raise RuntimeError('Broken fixture installation')")
        repair = client.post("/google/invite", headers=headers).json
        install(repair["ticket"], linked)
        assert (root / "publisher.dat").read_bytes() == credential
        assert not (root / "publication.ready").exists()
        data = client.get("/google/overview",headers={**headers,"X-VM-Id":linked})
        assert data.status_code == 200 and data.json["ram"]["total"] > 0
        assert client.get("/google/windows.zip",headers={"X-Monitor-Proxy":"local","X-VM-Link":invite["ticket"]}).status_code == 404
        assert not any(tmp.glob("*/monitor.zip")), "Command left a staged package behind"
        print("PASS: CMD, TLS, SHA-256, PowerShell, embedded runtime, confirmation, repair, publication, read, cleanup",
              "(Local Service)" if local_service else "(simulated scheduler)")
    finally:
        server.shutdown()
        server.server_close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--local-service", action="store_true", help="Run a temporary scheduled task under Local Service")
    parser.add_argument("--package", type=Path)
    options = parser.parse_args()
    with TemporaryDirectory() as temp:
        check(Path(temp), options.local_service, options.package)
