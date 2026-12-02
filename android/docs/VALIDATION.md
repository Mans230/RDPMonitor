# P1 capability stack validation — 2026-12-02

Integrated branch: `p1-integration`, stacked on `p0-integration` (PR #63).

- `:app:assembleDebug :app:testDebugUnitTest :app:lintDebug`: BUILD SUCCESSFUL.
- Android JVM suite: 222 tests, 0 failures, 0 errors.
- Android lint: 0 errors, 88 advisory warnings.
- Focused server tests: 31 passed (`test_screenshot_endpoint`,
  `test_mobile_pairing`, `test_alert_status_projection`).
- Included slices: fleet overview, home-screen widget/Quick Settings, alert
  rules/quiet hours/history, full telemetry and 3-day history, admin screenshot
  and hardening view, localization/adaptive launcher icon.
- App lock (`feat/p1-applock`, commit `6e318a1`) is **not** in this integration:
  its Compose journey tests hang in Robolectric's biometric prompt and require
  device acceptance.

Not verified: physical device, real biometrics/Passkey/Tailscale, widget/tile
host behavior, real screenshot capture, notification timing, and CI/release
signing. No production deployment or host action was performed.

# P0 integration validation — 2026-12-01

Integrated branch: `p0-integration`, based on `origin/feat/android-liquid-glass` (0.12.1).

- `:app:assembleDebug :app:testDebugUnitTest :app:lintDebug`: BUILD SUCCESSFUL.
- Android JVM suite: 177 tests, 0 failures, 0 errors.
- Android lint: 0 errors, 57 advisory warnings.
- Signed release: `:app:assembleRelease` with a temporary test keystore
  succeeded; APK Signature Scheme v2 verified. Package
  `io.github.mans230.rdpmonitor`, versionCode 18, versionName 0.12.1.
- Missing-signing-material `assembleRelease` fails with the configured
  `ANDROID_KEYSTORE_*` message; debug builds remain signing-free.
- Focused server tests: 57 passed (`test_mobile_pairing`,
  `test_mobile_invitations`, `test_bridge_diagnostics`, `test_pair_phone`,
  `test_panel_setup`, `test_alert_status_projection`).
- Full Python suite: 466 tests, 2 skipped, 1 failure and 3 errors. The
  `test_mobile_messages` failure reproduces on the unmodified `p0-release`
  baseline; the `test_suite_update` errors require an Administrator/SYSTEM
  runtime. Neither is caused by the P0 changes.

Not verified: physical-device navigation/Keystore/Passkey/Tailscale acceptance,
real background-delivery timing, notification permission UX on Android 13+,
release-key OAuth registration, and a production signed artifact. The release
APK used a disposable test key and must not be distributed.

# Signed release validation

From `android`, configure the four signing environment variables described in
[Signed releases](../README.md#signed-releases), then run:

```powershell
.\gradlew.bat --no-daemon :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
.\scripts\build-release.ps1
& "$env:ANDROID_HOME\build-tools\36.0.0\apksigner.bat" verify --verbose --print-certs app\build\outputs\apk\release\app-release.apk
jarsigner -verify -strict -verbose -certs app\build\outputs\bundle\release\app-release.aab
```

For an explicit version, run `.\scripts\build-release.ps1 -VersionCode 19
-VersionName '0.12.2'` or `.\gradlew.bat --no-daemon :app:assembleRelease
:app:bundleRelease -PversionCode=19 -PversionName=0.12.2`. Verify the
certificate fingerprint against the intended release key. A self-signed
certificate may cause `jarsigner -strict` to report trust warnings; inspect
the signature and fingerprint rather than treating an untrusted signer as a
valid production identity. Check a missing-signing-material build fails and a
debug build still works. On a device, exercise serialization-backed API data,
Compose navigation, HTTPS with OkHttp, browser handoff and credential sign-in
in the minified APK; a successful R8 build alone does not prove runtime behavior.

The Android OAuth client for release package `io.github.mans230.rdpmonitor`
must be registered with the SHA-1 of the certificate signing the installed
release APK. Store signing and app-store signing keys can differ.

# Foundation validation — 2026-11-25

Branch: `feature/android-companion`. Scope: Android companion only.

- `:app:assembleDebug :app:testDebugUnitTest :app:lintDebug`: BUILD SUCCESSFUL.
- Six JVM boundary/data tests, zero failures or errors.
- Android lint: zero errors, twenty advisory warnings (dependency versions and
  storage/style recommendations). No lint baseline hides findings.
- APK signature verification: passed, APK Signature Scheme v2.
- APK package: `io.github.mans230.rdpmonitor.dev`, version `0.1.0-foundation`,
  minimum API 26, target API 36.
- `git diff --cached --check`: passed.

Local artifact (ignored): `artifacts/RDPMonitor-Android-0.1.0-debug.apk`.
SHA-256:
`383e1472f8ff8ee47bb35b3aea3e53d68b0ad615f08c517067b4e413aba9c0e9`.

## Not verified yet

No Android phone is attached. Headless API 36 and API 26 emulator attempts did
not produce a usable device on this Windows host. Its acceleration check reports
that Windows Hypervisor Platform must be enabled. The API 26 software fallback
remained offline and was stopped. UI appearance, navigation, large text,
Keystore/browser behavior and actual device networking therefore still need a
phone or working emulator. Build success is not a substitute for these checks.

The server-side native pairing endpoints have not been implemented. No real
native Passkey exchange, live monitoring session or administrative action is
claimed as validated. The fixtures and workflow previews remain clearly marked.
No production bot, panel, firewall configuration or credentials were changed.

## TEST pairing milestone — 0.2.0

- Final Gradle build / seven JVM tests / Android lint: passed; zero lint errors,
  nineteen advisory warnings.
- Python suite: 331 passed. Browser Passkey tests: eight passed.
- Actual loopback TEST runner smoke: passed real read-only metrics, signed
  fixture authentication, explicit app consent, exchange, command denial and
  logout. Its generated fixture key was revoked afterward.
- APK v2 signature verification: passed.
- Artifact: `artifacts/RDPMonitor-Android-0.2.0-test-pairing.apk`.
- SHA-256: `bd5917c98f0d68fbf665fcd028ad685cfb72758d6ef4f7f5557faa3326273be5`.

Production capability remains unavailable; the supplied private URL was checked
read-only. The isolated TEST runner was stopped after validation. Native phone
Passkey/OS callback acceptance and production rollout are still outstanding.
See [the TEST plan and evidence](TEST_PAIRING.md).

## Native management milestone — 0.3.0

- Python suite: 332 passed, including administration grant isolation, CSRF,
  confirmation argument binding, replay rejection and mobile self-approval denial.
- Browser helper suite: 38 passed.
- Android JVM tests: eleven passed (seven core, four management/accounting).
- Final Gradle build and lint: passed, zero lint errors.
- APK signature: v2 verification passed.
- Artifact: `artifacts/RDPMonitor-Android-0.3.0-management.apk`.
- SHA-256: `ab7a359f6d41c5f019ee4291e865f075d12ce53704a7c9894d64d182c6625a80`.
- Physical-device interaction acceptance remains owner testing; the separate
  requested UX audit will report its method and findings against this version.

## UX corrections — 0.4.0

- Final Gradle debug build and lint: passed, zero errors.
- Android JVM suite: seventeen passed (including six UX regression cases).
- Python suite: 332 passed. Browser helper suite: 38 passed.
- APK v2 signature verification: passed.
- Artifact: `artifacts/RDPMonitor-Android-0.4.0-ux.apk`.
- SHA-256: `8fdbd52f3a57c68c0aea458830491871364c56bcd1416577b7886ece5d69a248`.
- See [UX fixes](UX_FIXES.md) for the report-to-change mapping and device limits.
