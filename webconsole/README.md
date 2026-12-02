# Hardened RDPWebConsole

Personal operator tokens, the request-confirmation protocol and audit semantics
are documented in [USAGE-AUDIT](../docs/USAGE-AUDIT.md) and
[SECURITY-CHANGES](../docs/SECURITY-CHANGES.md). Upgrade the HTML, Python server and
helper modules together; older clients cannot issue protected actions without
fresh server nonces. See [validation and rollback](../docs/VALIDATION.md).

Run from an **Administrator** terminal.

## Local use (recommended)

```console
python RDPWebConsole.py
```

Open `http://127.0.0.1:8399/` and enter the login token. To display or rotate it:

```console
python RDPWebConsole.py token
python RDPWebConsole.py rotate-token
```

Install local at-logon startup without opening a firewall port:

```console
python RDPWebConsole.py install
```

## Security defaults

- The login token is protected with Windows DPAPI and is never put in the URL.
- Administrator command/program execution is disabled (`exec_enabled=false`).
- File downloads are disabled (`downloads_enabled=false`).
- Sessions expire after 30 minutes and modifying requests require CSRF protection.
- Local mode accepts loopback clients and Host headers only.

Prefer a VPN for remote access. Direct remote mode requires a TLS certificate, private
key, and explicit source-IP allow-list; see the main `README.md` before using
`install-remote`.

## Private mobile file transfers

File transfers require the production passkey panel behind its configured private
HTTPS Tailscale Serve origin. Owner browser and owner administration app sessions
have read and upload access. Owner monitoring app sessions can list and download
only when the server explicitly sets `mobile_files_monitoring_read` to `true`.

Before enabling transfers, create `mobile-transfers` directly under the suite root
(`RDPWC_RDPDIR` when configured) on a local NTFS volume. From an Administrator
PowerShell in the suite root, run the following for a new folder:

```powershell
$transfer = New-Item -ItemType Directory -Path .\mobile-transfers
icacls $transfer.FullName /inheritance:r /grant:r '*S-1-5-18:(OI)(CI)F' '*S-1-5-32-544:(OI)(CI)F'
icacls $transfer.FullName
```

Check that the console identity can access the folder and that only trusted local
administrators or service identities can change the folder, its contents, or the
suite's parent hierarchy. Create any subfolders locally and keep their inherited
restrictions. Enable `"mobile_files_enabled": true` in
`webconsole/webconsole_state.json` and restart the panel. Omit the setting or set
it to `false` to disable the API. The service uses this one dedicated root even if
the console's legacy download settings allow other roots.

The `/api/files/v1/` API exposes the root, folder listings, downloads, and new-file
uploads. Downloads return a strong `ETag` that a client can send with `If-Match`
and `Range: bytes=<offset>-` to resume. Listings leave `etag` null. Transfers
are limited to 128 MiB per file. Upload chunks are at most 1 MiB. Send the session cookie, panel
`Origin` and `X-CSRF-Token` with upload mutations, and send a fixed
`Content-Length` and decimal `X-RDP-Offset` on each chunk. After a lost response
or a `409`, check the upload status with the same session before sending another
chunk. Upload records expire 30 minutes after creation or the last accepted
chunk, and the panel discards unfinished uploads when it exits. Files become
visible only after the declared size has arrived and the new name is available.
