# Windows VMs linked to a personal Google account

The Classic build opens the original Android app. For an existing private server, open its pairing link or choose **Paste pairing link** on **Connect your server**. Use **Administration** only when you need the original management tools and can approve the request with the owner passkey.

For Google-linked monitoring, choose **Google VMs** on **Connect your server** or **Server connections**. Sign in if prompted. The private monitor accepts the Google account previously verified for this host. Existing linked VMs appear under **My VMs**. Select a machine to view CPU, memory, uptime, session count, traffic and disks. Chart samples reset when the backend restarts. Fleet incidents and timeline events persist in the session database on upgraded hosts.

Open **Workspace** to customize the dashboard, switch VMs, find incidents,
review alerts and open the [advanced monitoring tools](ADVANCED.md). On the
relay computer the read-only fleet viewer has an **Advanced** tab.

## Add a Windows VM

1. Tap **Add VM** and **Copy command**. Keep the command private. The command includes a one-use invitation tied to the current sign-in and expires ten minutes after it was issued.
2. On the new 64-bit Windows VM, open Command Prompt as administrator, paste the complete command and press Enter. It starts PowerShell, checks the HTTPS certificate and SHA-256 of the package, and extracts an isolated Python runtime. The VM needs outbound access to the monitoring host on TCP 18443. There is no inbound listener on added machines.
3. Leave the PowerShell window open. Enter the six-digit code on the same **Add a VM** screen and choose **Confirm VM**. After confirmation, Windows registers a startup task under Local Service. Setup waits up to 30 seconds for the first accepted reading. Until then, the phone may show that no fresh reading is available.
4. If the terminal closes, reopen **Add VM** in the same sign-in and rerun the command. The installer recovers pending confirmation or repairs the existing connection. Each invitation allows up to three downloads. Use **Get a new command** when downloads run out, the old one expires or you enter five incorrect codes. Requesting a new command cancels the previous pending invitation. Signing out cancels pending invitations when the server is reachable. The original host already appears under **My VMs** and does not need a command.

A new phone only needs to sign in with the same account. Read-only access is separate from the private administration panel. The app can acknowledge incidents and opt in to notifications. It has no file browser or remote commands. The host must be reachable for sign-in and readings, including readings for other machines. Each extra publisher sends aggregate metrics and its computer name over HTTPS. The server stores its association and credential hash in SQLite and keeps recent readings in memory. Online phone sign-out revokes that session. Offline sign-out clears only the local copy. Sessions expire after 30 days.

## Repair and disconnect

The package contains an x64 Python runtime and a PowerShell installer. Running python.exe directly skips installation. Run the app command again on the same VM to repair a damaged runtime. The installer checks the saved endpoint and account before reusing a credential. If the account differs, disconnect the original account before switching. If setup reports no confirmed reading, check the Windows clock, outbound HTTPS and the RDPMonitor-GoogleAccount task. A saved credential survives temporary network failures.

To unlink an added VM, run this from an elevated PowerShell on that VM. It revokes its publisher credential and unregisters its scheduled task. The program files stay on disk.

    & "$env:ProgramFiles\RDPMonitor Account\install-account.ps1" -Remove

## Fleet health

On Android, open **Fleet health & incidents** from My VMs or **Health** on a machine dashboard.
Use the VM menu to narrow the fleet, incident inbox, timeline and backup evidence.
Acknowledgement keeps the incident open until a fresh reading proves recovery.
An older server still supports the original dashboards. Upgrade the relay before
using health. Existing publishers can keep sending readings without backup fields.

On the Windows relay host, an operator who already has read access to the
protected service directory can open the installed desktop_health.py with a
normal Python 3.14 installation including Tk. The background service runtime
omits Tk. The viewer opens sessions/google.db in read-only mode and displays the
local owner's fleet. Never relax the database ACL to run this viewer. No Windows
task or network listener is added. Timestamps are displayed in local time.

The standalone Windows viewer includes Tk. Build it from the project root using
an isolated Python 3.14 environment with PyInstaller 6.22.3 installed.

    python -m PyInstaller --onefile --windowed --name RDPMonitor-Health --distpath relay/.local/dist --workpath relay/.local/build --specpath relay/.local relay/desktop_health.py

The EXE looks for the upgraded host's database at
`%ProgramData%\RDPMonitorDirect\sessions\google.db`. It can run from a separate
folder. It will show unavailable data until the matching host schema is present.
For automated checks, pass `--check-database` followed by a synthetic fleet
database path. The viewer then creates its tabs hidden, loads the local VM,
and exits with status 0 on success. Never include a live database in a build.

The relay evaluates readings every ten seconds. Percentages disappear after
45 seconds without readings. A 90-second gap opens an availability incident,
including for a newly linked publisher that has never reported. A missing
reading does not establish that Windows powered off. If evaluation stops, the
health endpoint returns 503 and the desktop marks history as cached.

CPU or RAM at or above 90% for 60 seconds opens a warning. A disk at or above
90% opens one immediately. Recovery requires a fresh measurement below 85%.
These are fleet thresholds independent of Telegram settings. The timeline
includes changes in session count, detected restarts, backup outcomes and
incident transitions. It retains 200 events and 100 closed incidents per account,
plus all active incidents. Unlink removes the machine's monitoring records.
The timeline samples state and can miss changes between checks.

For monitoring-host outages, set health_heartbeat_url in the protected
google.json to a dedicated HTTPS pulse URL from an independently hosted
monitor. Configure that service to alert on missed one-minute pulses with a
grace interval for startup and transient failures. The optional empty POST
stops when evaluation stalls. It does not test the phone's network or the
public HTTPS proxy. Keep the URL private. Without an independent monitor
the relay cannot notify you of its own outage.

See [Windows backup evidence](BACKUP-EVIDENCE.md) and [optional Android
push](PUSH.md). Both integrations are off until configured. Notifications
are best effort. A full inbox remains available after missed pushes.

## Operations and permissions

* The optional [independent watcher](OFFLINE-WATCH.md) runs separately from
  Windows and the Google backend. It tracks missing first contact, outage and
  recovery and can retry a webhook on an independent channel. Provision the
  second host and operator destination separately.
* [Resource insights](INSIGHTS.md) explains the CPU, RAM and disk projections.
  Health details distinguish observed downtime and unknown intervals. The
  30-day figure includes the current UTC date and 29 preceding UTC dates, using
  only time observed during those dates. A new monitor has partial coverage.
* [VM settings](POLICY.md) covers favorites, groups, labels, scheduling, alert
  rules and undo. These snapshots contain monitoring preferences only.
  Maintenance suppresses push while retaining issues and timeline entries.
  An open issue can be snoozed for one, four or 24 hours. An issue still open at
  the deadline generates a single reminder. A recovery while muted stays in the
  inbox. The latest push result indicates provider acceptance, never proof that
  a phone displayed a message. The delivery worker batches simultaneous events
  per owner and transition and can retry after an interrupted send.
* [Team access](TEAM.md) is optional. Personal installations should keep
  shared_accounts disabled unless they need it. If enabling shared_accounts,
  also set team_subjects in private google.json to a list of allowed Google
  subject strings. An empty list admits only the primary account. Omitting the
  list preserves legacy shared mode, which admits any verified Google sign-in
  to its own account. Access to another account's VM still requires a grant.
  Sign-in admission is separate from sharing a specific VM.

## Maintaining the private host

Keep the service directory restricted to Administrators and SYSTEM with read and execute access for Local Service. Only the session directory and legacy publisher output need Local Service write access. Keep the private keys, live configuration and relay/.local out of source control. The APK contains the public origin and the public certificate. Address or certificate changes require a new APK and updated agents.

Before packaging, provision `relay/.local/google-assets/endpoint.json` from the same host configuration used for the APK. Include only `origin` (the HTTPS origin) and `cert` (the base64 DER public certificate). Keep private keys out of this file. A clean checkout intentionally has no default host.

Build the Windows archive using the Windows x64 Python 3.14 installation with psutil installed. Use a single logical CPU with below-normal priority and run each check sequentially.

    python -B relay/package_account.py relay/.local/windows.zip
    relay\.venv\Scripts\python.exe -B -m unittest discover -s relay
    relay\.venv\Scripts\python.exe -B relay/check_command.py
    Push-Location android
    .\gradlew.bat --max-workers=1 --no-parallel "-Pkotlin.compiler.execution.strategy=in-process" -PgoogleOnly=true -PversionCode=29 "-PversionName=0.17.0-google" assembleDebug testDebugUnitTest lintDebug assemblePersonal
    Pop-Location

The personal build enables R8 and resource shrinking. It retains the private .dev package and the registered debug signing key for in-place updates and Google sign-in. Keep the keystore private and archive the R8 mapping with each build. Use app/build/outputs/apk/personal/app-personal.apk for this installation.

The command test uses an ephemeral localhost certificate and a test identity. It exercises CMD, the archive, PowerShell, the outbound agent and the account protocol without registering real tasks. The optional --local-service flag runs the publisher under Local Service using a unique temporary task without a boot trigger. Both checks require a free loopback socket at 127.0.0.1 port 18443.

The app requests a summary for Home and Disks. History and Network request their respective time series via X-VM-View. Older clients that omit this header still receive the full document. The mobile app polls every ten seconds in the foreground and backs off to one minute during repeated errors.

To reproduce the JVM benchmark, preserve app/build/intermediates/runtime_app_classes_jar/debug/bundleDebugClassesToRuntimeJar/classes.jar from each Android build. Set JAVA_HOME to JDK 21, then run android/scripts/measure-monitor.ps1 with -BeforeJar, -AfterJar and -OutputDirectory. It uses synthetic data and runs three pairs of measurements, switching order on the second pair. It measures data processing only. Startup, Google account selection, network latency and frame rendering require a phone.

On an existing Google deployment, after checking the APK signing certificate and launcher, run the following in elevated PowerShell.

    .\relay\install-google.ps1 -Mode Update

The update preserves the Google owner, existing session database, TLS keys and firewall rule. It restarts only the monitoring and HTTPS tasks and checks private routes. The separate Stage and Switch modes are for migrating an older Direct deployment. The desktop OAuth configuration option in google_setup.py applies to initial host provisioning. Added machines use the app command.
