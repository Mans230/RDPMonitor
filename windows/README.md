# RDP Monitor for Windows

Windows 2.1.0 follows the Liquid Glass design in Android 0.13.0 (build 21,
commit `bf9297b`). The left rail keeps Overview, Bandwidth, Activity and Manage
together, with extra shortcuts for desktop use.

Run **RDPMonitor.exe** on a 64-bit Windows desktop with .NET Framework 4.8.
The portable app needs no separate installer, Python environment, administrator
prompt or Telegram credentials. It does not start the bot, install tasks, change
Windows policy or open a network listener.

## Start here

Extract the ZIP to a local folder before opening **RDPMonitor.exe**. To verify
the download, run `Get-FileHash .\RDPMonitor-Windows-x64.zip -Algorithm SHA256`
in PowerShell and compare the result with the checksum from a trusted source.
To update, close the running copy, including the tray icon, and extract the new
version into a separate folder. Keep the previous version until the new one opens.

For a Start menu shortcut, leave demo mode and choose **Desktop settings →
Install for me**. The app verifies the executable and documentation in
`%LOCALAPPDATA%\Programs\RDP Monitor\2.1.0` before switching the shortcut.
If installation fails, the portable copy still works. To roll back, exit the
app and open the previous version from its own folder. To remove an installed
copy, delete its version folder and the RDP Monitor shortcut under
`%APPDATA%\Microsoft\Windows\Start Menu\Programs\RDP Monitor`.
Run `RDPMonitor.exe --self-test` for an isolated startup check. Exit code 0
means the demo window loaded without accessing saved profiles.

- Select **Connect → Explore demo** to try the interface with sample data.
  Demo forms cannot submit operations. **Leave demo** restores the last selection.

- **On this PC** the overview starts sampling immediately. CPU and network rates
  need two observations. Select a metric to graph it. Use the arrow keys or
  point at the graph to inspect a sample.
- **For an existing local installation** put the executable beside `rdp_suite.py`
  or select **Backups → Choose folder**. Select the local folder that
  contains `rdp_suite.py` and `webconsole`. The app reads reports without running
  scripts from the selected directory.
- **For a private server** select **Add server** and follow the pairing steps
  below. Click the computer name in the top bar to switch computers. Only the
  selected computer is monitored.

The app starts with the last selected server when possible. A second launch in
the same Windows session brings the existing window forward. Closing the window
exits. To keep it running out of the way, turn on **Desktop settings → Minimize to
notification area** and minimize it. Double-click the tray icon to restore.

## Connect a private server

1. Connect the PC and the server to Tailscale. The server needs a passkey-enabled
   RDP Monitor WebConsole with native code pairing enabled. On that server,
   `python rdp_suite.py bridge-check` checks the existing route and pairing setup.
2. Select **Add server**, enter the private address such as
   `https://server.example.ts.net` and choose **Get pairing code**. Use the
   server's HTTPS origin without a page path, credentials or query. By default
   the app accepts Tailscale DNS names on port 443. For another trusted DNS
   name or port, select **Custom HTTPS host or port**. IP literals are excluded.
   **Check connection** tests reachability. **Save address** stores a profile
   without authorizing it.
3. Choose **Open approval page** or run **Pair Phone.cmd** on the server. Older
   panels call this page **Pair phone**. Sign in with an approved owner passkey,
   type the code displayed in the Windows app, and approve monitoring access.
   The code lasts up to five minutes. Leave the app on the Connect screen
   until it connects. Cancel or leave the page to stop waiting.
4. To end access, select **Connect → Sign out**. **Remove** also forgets the
   address. If the server is unreachable, revoke the session in the panel or
   let the session expire. The desktop app clears its local credential even
   when it cannot reach the server.

You can also copy a one-time invitation from **Pair Phone** and choose
**Paste pairing link**. Review the destination before connecting. Invitations
and short codes grant monitoring only.

### Administration

For owner access, sign out of an existing monitoring session first. Select
**Administration**, enter the server address and choose **Get pairing code**.
Open the approval page on the same PC. Verify the origin and matching code,
sign in using the owner passkey, then approve administration. Paste the
one-time return link into the Windows app within 60 seconds. This requires
the updated WebConsole approval page included in this checkout. Older panels
support monitoring but may only offer the Android return flow.

The app never imports a browser cookie. Only the requested session scope is
accepted. A server may require a new pairing after 30 minutes idle, passkey
revocation, a panel restart or a change in network identity.

**Manage** groups protection, backups, RDP users, cloud and images, command
tools, updates, private access, and settings. Search by group or operation.
Review the destination and arguments before confirming. The review expires
after 55 seconds. A timeout can leave the outcome unknown. Check the server
before trying again. Server permissions still apply. In backup source, image
and SSH key forms, **Browse server** fills in a remote path. Open a directory
and choose **Use this folder** to append it to the backup source list.

**Server files** uses the panel's optional transfer folder. The server must
enable transfers and grant your session access. Downloads require a new
filename. Uploads require administration and a separate confirmation. The
limit is 128 MiB. Stay on the page during a transfer. Leaving cancels the
request. The client checks the server offset after a lost upload response.
Downloads can resume twice with a matching ETag and require SHA-256 verification.
Refresh the listing before retrying an interrupted upload.

## Read the dashboard

| View | What it shows |
| --- | --- |
| Overview | Memory pressure, CPU, download and upload in Mbps, sessions and storage. Open CPU & memory to compare time windows from 30 seconds to 24 hours. Local history begins when you connect. |
| Activity | Recent events, running apps and processes. Double-click a process or press Enter to inspect its app. Recorded app history requires the private panel. |
| Processes | Filter by name or PID. Select a column heading to sort. CPU is a share of the machine's logical processors. Memory is the working set. A private panel returns a subset of processes. |
| RDP & users | Signed-in users, including disconnected sessions. A local block count comes from suite tracking and does not establish effective firewall policy. |
| Bandwidth | Live rates, cumulative adapter counters and the suite's optional daily bandwidth ledger. Tunnel and physical adapters can count the same transfer. Remote daily totals load when you enter the page or choose **Refresh totals**. |
| Backups | Local supervisor heartbeat, last reported worker state, last attempt and success, and up to 100 recent local ZIP archives. A worker report is historical. Listing an archive does not verify its contents. Select Backup policy & recovery for server settings. |

A dash means a reading was unavailable. A failed refresh keeps the last sample
and its timestamp. A stalled server is marked stale. Expired authorization clears
the readings. The graph builds up to the selected time range and leaves gaps
for missing samples. **Export CSV** saves up to 30 minutes of retained readings
with UTC timestamps and byte rates, without usernames, process names or session
credentials. Changing computers or exiting clears the in-memory history.

**Desktop settings** offers light and dark themes, reduced motion, an optional
background picture for this session, 2, 5 or 10 second refresh intervals,
always-on-top and tray behavior.

**Offline readings** are off by default. When enabled, the app keeps a
timestamped reading for up to eight signed-in servers in the encrypted settings
file. This includes CPU, memory, drives and up to 40 process names, IDs and
usage figures. Signing out or session expiry clears the corresponding reading.
Switching this option off removes all saved readings.

**Desktop alerts** are off by default. Choose 80%, 90% or 95% for a Windows
notification when CPU, memory or disk usage stays at or above the limit for
30 seconds. Each resource rearms after it drops more than five percentage
points below the limit, or monitoring restarts. Check the last incident here,
test delivery or mute notifications on this PC for 1, 8 or 24 hours. Muting
applies across server switches. Monitoring runs while the app is open,
including in the tray. Windows notification settings control delivery.
These preferences do not change the server's alerts.

For a paired server, **Server** follows the remote thresholds, mute state,
escalation and recovery. It checks every 15 seconds and requires the updated
WebConsole endpoint `/api/stats?view=alert-status` included with this release.

| Shortcut | Action |
| --- | --- |
| Alt+1 through Alt+5 | Overview, Processes, RDP & users, Bandwidth, Backups |
| Alt+6 or Alt+7 | Connect or Desktop settings |
| Alt+8, Alt+9, Alt+0 | Protection, Activity, Server files |
| Ctrl+K, Alt+Left | Search Manage, go back |
| Ctrl+F | Find a process |
| F5 | Refresh once, including while paused |
| Ctrl+P | Pause or resume automatic refresh |
| Escape | Cancel pairing or clear the focused process filter |

## Storage and removal

Preferences and saved server sessions are stored together in
`%LOCALAPPDATA%\RDPMonitor\Desktop\desktop.dat`, protected with current-user
Windows DPAPI. Pairing requires no passwords, passkey private keys or bot tokens in the desktop app.
If another RDP session saves changes first, reopen the app to load them before
making more changes. A stale copy cannot overwrite the updated file.
Sign out of paired servers before removing the app. After closing it, delete
the executable and, if desired, the desktop settings file. The suite, scheduled
tasks, server data and your exported CSV files are separate.

## Troubleshooting

- **The app will not open.** Check that Windows is x64 and has the full .NET
  Framework 4.8 or later with WPF. Check whether the app is already in the tray.
  If Windows blocks the unsigned file, verify its source and follow your
  organization's application policy.
- **The source build fails.** Close running copies, use a writable local folder
  and check that the Framework MSBuild tools are available. Python 3 is needed
  for the pairing checks and packaging. You can build the app alone with
  `windows\build.cmd`. If packaging reports a version mismatch, check that the
  application manifest and assembly version agree and rebuild.
- **Settings cannot be read.** Use the same Windows account and check the folder
  permissions. Close software holding the file open. If asked to reset, choose
  **No** to preserve the file and exit. Resetting requires pairing again.
- **An authorization expired.** Select **Pair again** on the Connect screen and
  use a fresh code. A cancelled or expired pairing can be restarted there.

## Build from a source checkout

Double-click **RDP Monitor.cmd** in the repository root. It builds with the
Windows .NET Framework MSBuild tools and opens the app. To build without
launching, run the following from the repository root.

```powershell
.\windows\build.cmd
.\windows\bin\Release\2.1.0\RDPMonitor.exe
```

The optional `python rdp_suite.py desktop` command opens a built executable
or a portable copy beside the launcher. Automatic server updates exclude the
desktop binary. Replace the portable executable separately while it is closed.

For checks and packaging, put Python 3 on PATH for the offline pairing contract.
The desktop app has no third-party runtime packages.

```powershell
.\windows\build.cmd test
.\windows\build.cmd test --screenshots
.\windows\build.cmd test --benchmark
.\windows\package.ps1
```

The test executable uses real local read-only counters and isolated suite files,
a simulated HTTP transport, the Python pairing module and off-screen WPF windows.
Screenshot tests use fixture data for saved captures. They
remain under ignored `test-runtime\windows\`. The package script runs checks,
then writes `windows\bin\RDPMonitor-Windows-x64.zip` and its SHA-256 checksum.
The ZIP includes the executable, this guide, the suite license and both Geist font licenses.

The optional benchmark runs without Python. It times local read-only sampling,
the first CPU reading in a new monitoring session, history, and WPF updates with
360 simulated processes grouped into 180 apps. Compare medians on the same PC
at the same display scale. Layout timings exclude display composition, process
startup and live server latency. The sampler uses bulk Windows process and
adapter counters with a managed fallback when native data is unavailable.

These checks do not prove live Tailscale reachability, actual owner passkey
approval or Windows notification delivery. Use your own trusted build or a
verified distribution. Local builds are unsigned.
