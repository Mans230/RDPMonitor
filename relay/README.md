# RDPMonitor Connect preview

For the Google-only Android build on an existing Windows VM, see [Google monitoring](GOOGLE.md). The USB preview below is a separate legacy path.

## Local test on this Windows machine

This mode uses the Windows operator's approval and a verified Google login on the phone. It does not require the desktop OAuth client. The hosted mode below uses Google on both sides. Local mode works only with an Android device or emulator connected to this machine via ADB. It cannot reach a phone over the internet.

1. From relay, create the Python environment as shown below if needed. Run ` .\.venv\Scripts\python local.py prepare` once. The debug build trusts the generated certificate only for localhost. Keep .local private. A regenerated certificate requires rebuilding the APK.
2. From android build with ` .\gradlew.bat --max-workers=1 "-PrelayOrigin=https://localhost:8788" assembleDebug`. Install that debug APK on the test device. Register its signing fingerprint and package in the Google project.
3. Use `adb reverse tcp:8788 tcp:8788` with that device connected. From relay run ` .\.venv\Scripts\python local.py run --email your-google-email`. The console displays the VM verification code. The service listens only on 127.0.0.1.
4. Open Server connections → Google relay, choose the specified Google account and compare the entire phone fingerprint. Type yes on Windows only for a matching device. Enter the VM code on the phone. The preview binds the first verified Google subject to the local database. Use the same account on subsequent runs.
5. Ctrl+C ends the local session. Remove the mapping with `adb reverse --remove tcp:8788`. Reapproval is required on restart. The preview shows the latest VM sample while the dialog is open.

## Hosted mode

The phone opens **Server connections → Google relay**. A separate login keeps the existing private panel and its saved sessions independent. A new APK needs a fixed HTTPS origin. A build without it displays setup guidance. No public VM port, VPN, panel cookie or remote command endpoint is used.

## Host preparation

Use a dedicated DNS name and trusted HTTPS termination on a host independent of the monitored VM. Keep port 8787 private. Set WEB_CLIENT_ID to the public googleWebClientId in android/gradle.properties and DESKTOP_CLIENT_ID to the client_id of a Google OAuth Desktop app in the same project. Register the Android package and signing certificate for the build in Google Cloud (debug package io.github.mans230.rdpmonitor.dev). Add OAuth test users when applicable. Do not copy the desktop JSON to the relay.

From the relay directory on the host, with both environment variables set, run

    docker build -t rdpconnect:preview .
    docker run -d --name rdpconnect --restart unless-stopped -p 127.0.0.1:8787:8787 -e WEB_CLIENT_ID -e DESKTOP_CLIENT_ID -v rdpconnect-data:/data rdpconnect:preview

Alternatively install requirements.txt in a virtual environment and run python server.py from a protected, writable directory. Use one instance with persistent SQLite storage. Proxy only /v1/* to 127.0.0.1:8787. Require TLS, set a 128 KiB body limit, rate-limit requests, disable caching and never log Authorization headers or bodies. For a private deployment restrict Google OAuth access to intended accounts. An unauthenticated GET /v1/phones must return 401. Stop the container to roll back and retain the volume. The direct panel is unaffected.

## Windows

Run these commands from relay in PowerShell under the Windows user that will publish. Replace the example hostname and path. Use the same HTTPS origin when building the APK.

    python -m venv .venv
    .\.venv\Scripts\python -m pip install -r requirements.txt
    .\.venv\Scripts\python connector.py enroll --url https://relay.example.org --client C:\Private\desktop.json --name "Windows VM"
    .\.venv\Scripts\python connector.py run

The first command to enroll opens a browser and uses a temporary loopback callback. The connector keeps its signing key, approval list and publisher credential protected by current-user DPAPI in %LOCALAPPDATA%\RDPMonitorConnect\publisher.bin. Keep the run command open. For unattended operation schedule it under that same user with an absolute Python and connector path. No startup task is installed automatically.

## Android and pairing

From android run

    .\gradlew.bat "-PrelayOrigin=https://relay.example.org" assembleDebug testDebugUnitTest lintDebug

Open the relay view and sign in with the same account. In another Windows terminal run

    .\.venv\Scripts\python connector.py phones
    .\.venv\Scripts\python connector.py approve --fingerprint FULL_PHONE_FINGERPRINT

Compare the entire fingerprint with the phone before approval. Enter the 24-character VM verification code displayed by Windows on the phone. The app saves the code after authenticating the first reading. A new key requires fresh approval. Revoke a lost device using connector.py revoke --fingerprint FULL_PHONE_FINGERPRINT. Revocation prevents new deliveries, including for previously approved keys. A revoked key cannot be reapproved through this preview.

## Limits and checks

The server sees Google subject IDs, VM names, device public keys, heartbeat times and traffic metadata. It retains the latest signed ciphertext for each approved phone. VM and phone clocks must agree. Foreground refresh is every ten seconds. An old reading is rejected after 45 seconds. A missing heartbeat can also mean the connector stopped. Reopen and sign in when the Google ID token expires. No background push, file or management actions, production failover, account deletion UI or publisher rotation UI yet. A compromised publisher credential requires disabling the affected enrollment on the host. Limit the preview to trusted users.

Run python -m unittest -v in relay. python make_fixture.py regenerates disposable Android test data using the Windows packet encoder. Never substitute actual keys. Test a real phone and Windows account before relying on alerts or retiring direct connectivity.

Google references: [desktop OAuth](https://developers.google.com/identity/protocols/oauth2/native-app) and [server token verification](https://developers.google.com/identity/gsi/web/guides/verify-google-id-token).
