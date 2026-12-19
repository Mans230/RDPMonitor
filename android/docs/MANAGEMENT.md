# Native management milestone — 0.3.0

Replaces the old workflow outlines with native data views, forms and explicit
action review. No section requires opening the web panel to perform its
implemented operations.

## Permissions and upgrade

Existing app sessions remain monitoring-only. The new app requests the distinct
`administration` scope during a fresh browser pairing. The owner consent page
explicitly describes account, firewall, execution, backup and power permissions.
Only an approved owner Passkey can grant it. Mobile sessions cannot approve other
app sessions. Raw file downloads remain outside the mobile API allow-list.

### What each scope includes

**Monitoring** (`monitoring:read`) is a read-only allow-list — see
`READ_PATHS` in `webconsole/mobile_pairing.py`: live session and stats reads
(`/api/session`, `/api/stats`), resource and network history (`/api/history`),
app history and icons, bandwidth usage (`/api/bandwidth/usage`), bounded disk
folder metadata (`/api/disk/usage`, names and sizes only, never file content)
and the bounded working-directory list (`/api/disk/processes`), plus the command
reference (`/api/docs`, a generated static COMMANDS.md text file). Monitoring
sessions cannot read recorded audit events, protection state, backups, setup,
RDP policy, settings, users, services, diagnostics or bandwidth connections,
and cannot run any action. The app never requests those paths in a monitoring
session: administration-only sections show a capability card instead, Activity
shows live process data with a "Recorded events require administration" notice,
and the More directory labels administration-only entries.

**Administration** adds the management allow-list (`MANAGE_PATHS`) on top of
`READ_PATHS`: security/protection, RDP policy, users, services, sysinfo,
netstat, backups, setup (including browse and jobs), suite updates, settings,
traps, automation, diagnostics, recorded audit events (`/api/audit`), usage
summaries and bandwidth connections. With an administration session the app can
also run reviewed server actions. `/api/audit` returns the full recorded event
log with no monitoring-scoped filtering, so it is deliberately not in
`READ_PATHS`.

Install the new APK, open server connections, select the saved address and check
the connection to approve the new permissions. Existing Passkeys still work;
there is no need to register a replacement key.

## Native sections

- **Protection:** security/RDP posture, blocked addresses, traps, block/unblock,
  subnet controls, lockdown and panic state.
- **Backups:** archive and worker status, progress, sources, schedules, cloud
  destinations, backup now, restore review and verification drill.
- **RDP & users:** local accounts, active session IDs, allow-list edits, port
  changes, messages and session logoff.
- **Cloud & images:** guided Drive/OneDrive/Dropbox sign-in, native storage
  provider fields, token import, OAuth client settings, connection tests,
  destination selection, image creation/upload/stop/link and job answers/cancel.
- **Command center:** services, process termination, program launch, commands,
  diagnostics, automation, temporary file cleanup, file/log delivery to Telegram
  and reviewed power controls. Existing execution gates remain enforced.
- **Updates:** release status, channel check, validated update application and
  automatic-update settings. Installation may restart the bot and panel.
- **Settings & alerts:** real setting values, contextual edits, alert mute/resume,
  test notifications and usage reporting.
- **Private access:** access configuration, app-session scope/expiry, revocation
  and native disconnect.
- **Bandwidth:** real daily ledger, billing-cycle totals, quota, coverage metadata,
  adapter/connection detail and the server's scope caveat. Missing data is not
  fabricated as zero; the chart scales to actual recorded amounts.
- **Storage & disks:** per-volume capacity, filesystem, mount and the monitor's
  own alert-threshold state; measured read/write throughput, IOPS and average
  service time from psutil; a bounded on-demand folder scan with lower-bound and
  access-denied rows; and process working directories that stay unknown when
  psutil denies them. Queue depth is not exposed by psutil and is shown as
  unavailable, never as zero.
- **Activity:** grouped recorded audit events, process CPU/RAM and reviewed
  process termination. Audit events are not presented as a complete incident feed.

Server folders/files can be browsed with parent navigation and pagination.
Existing backup sources/schedules/targets prefill the edit forms. Storage
provider fields exclude stale inputs from another provider. Secrets are kept out
of confirmation text and are not persisted as form drafts.

## Confirmation and navigation

Server changes first prepare a nonce bound to the exact action/arguments. A
separate native dialog identifies the server and effect. Changed, expired and
replayed nonces fail server-side. Session revocation uses the dedicated
CSRF-protected endpoint with a native confirmation. Failed requests are never
automatically repeated as writes. Demo mode cannot read or mutate a server.

Opening server connections preserves the current session and provides Back to
monitor. Section switches cancel obsolete data loads rather than dropping the
new destination's request. Data failures remain visible with explicit retry.

## Validation and limits

The Python suite includes administration-consent, CSRF, action argument binding,
nonce replay and monitoring-session isolation. Android tests cover provider field
isolation, secret redaction, process IDs, cycle accounting and supported update
operations. Builds and signatures are verified before delivery.

Physical Android interaction acceptance belongs to the owner. A requested
separate UX review will identify navigation/confusion findings against this
version and distinguish source-traced findings from actual device observations.
The app retains explicit refresh controls for long-running job/progress views;
it does not run administrative jobs merely by opening a section.

Private-origin boundary: custom DNS names and HTTPS ports are supported, but DNS syntax does not prove a server is private. The server still enforces its loopback/private-proxy client checks. TLS validation, exact configured origin matching and PKCE remain required. Local `private-enable` enables mobile pairing by default, including reconfiguration; pass `--no-mobile-pairing` to keep it disabled.
