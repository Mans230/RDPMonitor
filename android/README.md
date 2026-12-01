# RDPMonitor for Android

Native Kotlin / Jetpack Compose companion, developed separately from the Windows
runtime. Version 0.12.1 includes compact navigation, code pairing, scoped transfers,
live metrics and application history. It also recovers expired uploads from the
staged local copy. See [UX corrections](docs/UX_FIXES.md)
and [native management](docs/MANAGEMENT.md).

## Run it

Requires JDK 21, Android SDK platform 36 and build tools 36.0.0. Set `JAVA_HOME`
and put `sdk.dir` in an untracked `local.properties`, or set `ANDROID_HOME`.

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

Install `app/build/outputs/apk/debug/app-debug.apk`. Android 8.0 / API 26 or newer
is required. The debug application ID ends in `.dev`, so it can coexist with a
future release build. Release signing credentials do not belong in this repo.

## Signed releases

From `android`, with JDK 21 and Android SDK platform/build tools 36 installed,
set the following in a private shell. Use the existing release key for updates;
do not commit the keystore, passwords or generated artifacts.

```powershell
$env:ANDROID_KEYSTORE_PATH = 'C:\secure\rdpmonitor-release.jks'
$env:ANDROID_KEYSTORE_PASSWORD = [Net.NetworkCredential]::new('', (Read-Host 'Keystore password' -AsSecureString)).Password
$env:ANDROID_KEY_ALIAS = Read-Host 'Key alias'
$env:ANDROID_KEY_PASSWORD = [Net.NetworkCredential]::new('', (Read-Host 'Key password' -AsSecureString)).Password
.\scripts\build-release.ps1
# Equivalent Gradle invocation:
.\gradlew.bat --no-daemon :app:assembleRelease :app:bundleRelease
```

The four `ANDROID_*` values may instead be supplied as Gradle properties of the
same names, preferably in a protected user-level `gradle.properties`; properties
take precedence over environment variables. Relative keystore paths resolve
against the `android` directory. The script requires the passwords and alias in
the environment and accepts `-KeystorePath`. A missing signing value or file
fails the release build; debug builds do not require signing material.

Defaults are version code `18` and version name `0.12.1`. For a new release,
choose a monotonically increasing version code and a matching version name:

```powershell
.\scripts\build-release.ps1 -VersionCode 19 -VersionName '0.12.2'
# Or: .\gradlew.bat :app:assembleRelease :app:bundleRelease -PversionCode=19 -PversionName=0.12.2
```

Record the version, commit and signing certificate fingerprint with the release
and tag that commit (for example, `android-v0.12.2`) according to the release
process. Building does not create a tag, publish or deploy. Outputs are
`app/build/outputs/apk/release/app-release.apk` and
`app/build/outputs/bundle/release/app-release.aab`.

For CI, configure repository secrets `ANDROID_KEYSTORE_BASE64` (base64-encoded
keystore file), `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` and
`ANDROID_KEY_PASSWORD`. Non-PR runs with all four build and retain signed APK/AAB
artifacts; none configured skips the job's build, and partial configuration
fails. PRs never access these secrets. The existing suite publication job is
unchanged. Set the CI variable `GOOGLE_WEB_CLIENT_ID` if Google sign-in is required.

The release package `io.github.mans230.rdpmonitor` needs its own registered
Android OAuth client for the **release signing certificate SHA-1**, distinct from
the `.dev` debug client. Obtain the SHA-1 from the release certificate using
`keytool -list -v -keystore <keystore> -alias <alias>`. If Google sign-in is
used, also supply the appropriate web client ID via `-PgoogleWebClientId=...`.
An upload key and an app-store app-signing key may have different SHA-1s; register
the certificate that signs the APK installed on the device.

Choose **Explore offline demo** to inspect every native destination without a
server. All demo screens are explicitly marked; none execute Windows commands.

To check a server, enable Tailscale on the phone, then enter its HTTPS address,
for example `https://server.example.ts.net`. Only canonical `.ts.net` HTTPS
origins on port 443 are accepted in this milestone. The real `/health` endpoint
is checked with normal certificate validation. Saved addresses contain no bot
tokens. **Open secure web panel** uses the external browser and the existing
Passkey / Telegram owner approval flow.

## Pair from Windows

1. Keep Tailscale connected on Windows and Android. Enter the private server
   address in Android and select **Connect server** to get a five-minute code.
2. On Windows, open **Pair Phone.cmd** or run `python rdp_suite.py pair-phone`
   from the installed suite. Sign in with an approved owner passkey if prompted.
3. Enter the phone's code on that Windows page and approve it. Android finishes
   monitoring sign-in without opening a phone browser and saves the session.

The APK and Windows server must both support code pairing. Run
`python rdp_suite.py bridge-check` on Windows to check the running server.
The launcher refuses to open the pairing page when an older server lacks it.
Installing only the APK does not add the required server endpoints.

The Windows page also supports **Create pairing link**. Open the link on Android,
or use **Paste pairing link** in the app, as an alternative to entering a code.
The owner can revoke sessions on the same Windows pairing page.

Links expire after five minutes and grant monitoring only. Administration
continues to require its own browser consent. The manual server-address flow
also remains available.

## Implemented

- Private server profiles, health checks, connection feedback and deletion.
- Native overview: CPU, memory, disks, rates, sessions, and bounded history chart.
- Native bandwidth preview: daily totals, download/upload and quota accounting.
- Activity and process views; grouped Protection, Backups, RDP access, Cloud,
  Commands, Updates and Access workflow outlines.
- Foreground-only polling and retention of previous readings on refresh failure.
- Keystore-encrypted native session storage and a tested PKCE callback boundary.

For code pairing, enter the private server address in Android and select
**Connect server**. Open **Pair Phone** on Windows, sign in with the owner's
passkey, and enter the code shown on the phone. Android completes monitoring
sign-in when the owner approves. The code is valid for up to five minutes.
Use browser approval for administration access.

On Windows, run `python rdp_suite.py bridge-check` to check the private HTTPS
route and running pairing configuration without opening a browser. The suite's
`status` command now reports queued notification counts and the oldest pending
item without exposing notification text or recipients.

## Application monitoring

On a compatible server, **Activity > Apps** shows Windows icons when they are
available and opens each executable group's live readings and past 24 hours of
CPU and working-set memory. The Windows panel records up to 60 advertised
groups each minute even when Android is closed. Missing samples appear as
gaps. Android loads app history and icons on demand. Live Activity refreshes
roughly every two seconds in the foreground on a healthy connection.

## Server files and desktop

Open **Server files** from **More** or **Network & bandwidth**. The Windows
owner must enable and prepare the dedicated transfer folder. See the
[Windows transfer setup](../webconsole/README.md). Android can show
read-only access when the owner enables downloads for monitoring sessions.
Uploading requires administration approval. Use Android's file picker to
select the source or save location. Keep the screen open to resume after a
network interruption. The current version keeps transfer progress in the
current app screen and session.

Under **More > RDP & users**, an administration session can open Windows App
using the selected private host and its reported RDP port, or copy that
address to use manually. Windows App still verifies the Windows sign-in and
the host's Remote Desktop access policy.

## Current limits

The panel supports browser Passkey pairing with a matching code and PKCE.
Monitoring and administration are distinct grants. Existing monitoring sessions
remain restricted until the owner approves a fresh administration request.
Native sections use the existing validated server operations and execution gates.
See [management permissions and coverage](docs/MANAGEMENT.md) and
[the original TEST setup](docs/TEST_PAIRING.md).

Tailscale remains a separate prerequisite. This app does not install it, expose
the server publicly, or replace it with a shared token. Production deployment is
performed after automated checks under the owner's standing authorization.

## Structure

```text
app/src/main/java/io/github/mans230/rdpmonitor/
  MainActivity.kt           external-browser handoff and lifecycle
  RdpViewModel.kt           profiles, connection and foreground polling
  core/model/              immutable application models
  core/network/            bounded HTTPS API client
  core/security/           private origins, PKCE and callback validation
  core/storage/            Android Keystore-backed session persistence
  data/                    API decoder and explicit offline fixtures
  feature/connect/         server onboarding
  feature/overview/        resource monitoring
  feature/bandwidth/       traffic and quota preview
  feature/activity/        incidents and processes
  feature/more/            grouped workflows
  ui/                      navigation, shared chart/components and theme
```

See [the integration plan](docs/INTEGRATION.md) before implementing server support.

## Design

Uses neutral dark and light surfaces, grouped controls and fixed bottom
navigation. System typography, monospaced readings, scrollable content and
fixed-height charts support phone and tablet layouts.
Unknown readings remain absent; a history gap is not rendered as zero traffic.

Validation covers origin isolation, RFC 7636 PKCE, callback expiry/state,
ambiguous callback rejection, decoding missing versus zero readings, and
reconciliation of fixture traffic totals. It does not establish production
WebAuthn interoperability. Real phone pairing and live private-network access
require device acceptance against a configured server.
