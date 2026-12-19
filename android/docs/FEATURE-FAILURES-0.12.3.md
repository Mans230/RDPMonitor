# RDPMonitor feature failure review — 2026-12-09

The requested priority is features that fail or show errors. The follow-up scope
names administrator approval, navigation/motion, Google/sign-in, cache, transfers,
permission prompts, spacing, the header and tool organization. This repairs the
0.12.2/P0 app at `7ec36ea`, preserving its visual identity and native components.

## Verified causes

1. **Live file transfers are not configured.** A read-only inspection of the
   installed Windows suite found the transfer module present, but no
   `mobile_files_enabled` or `mobile_files_monitoring_read` settings and no
   `mobile-transfers` directory. The private HTTPS health endpoint answers
   successfully with Passkey authentication and code pairing enabled. Health
   alone therefore does not prove that file transfers work.
2. **The files page gives incomplete recovery guidance.** A 404 can mean a
   disabled/unprepared transfer service, yet the page claimed the API was absent.
   An administration connection denied by the server offered only retry.
   Monitoring denial copy implied that all file transfers require administration,
   although the backend supports opt-in read-only browsing/downloads.
3. **Network readings disagree between screens.** The overview and history used
   legacy rate fields directly, bypassing the measured network interval's
   unavailable/stale status. The bandwidth screen already treated that status
   differently. A visible number could therefore look current on one page and
   unavailable on another.
4. **Reapproval discards the working monitor too early.** Starting an
   administration request cleared the current snapshot/connection before owner
   approval. Cancellation could leave the user back in connection setup.
5. **The header competes with the server name.** Back, theme, background
   appearance and refresh crowded the selector on a narrow phone. Onboarding
   also stacked branding and Back on separate rows. Resource history was buried
   among advanced administration tools rather than the monitoring tools.

## Repairs

- Explain server setup or an older server without asserting which one caused a
  404. Distinguish denied access from expired sessions.
- Preserve the request's error and offer sign-in recovery for denied
  administration access. Explain monitoring-download policy separately from
  administration approval for uploads. Retry performs a new request.
- Use one rate selector in overview, history and bandwidth. Measured intervals
  supply current rates; unavailable/stale intervals do not reuse legacy numbers.
  Older servers without interval telemetry remain supported. Cached/disconnected
  readings are not presented as live network rates.
- Keep all server permissions, origins, sessions and transfer limits intact.
- Retain the current connection during same-profile, same-origin reapproval;
  cancellation returns to monitoring. A different server never inherits readings
  or administration. A successful exchange/refresh remains authoritative.
- Name administration approval clearly and distinguish it from Google sign-in.
  Provide a direct local-workspace fallback on the Google page after provider
  failure; this grants no server access.
- Combine onboarding Back/branding/theme into one row. On narrow monitoring
  headers keep theme, refresh and the server selector, while Appearance remains
  under More. Preserve 44dp actions and test selector space at large text.
- Group tools by Monitoring, Files & connections, and Server administration.
  Promote resource history into Monitoring. Search and advanced tools remain.

## Requested journey coverage

| Area | Evidence and practical limit |
| --- | --- |
| Administrator approval | State regression for same-server reapproval and cross-server denial; native approval presentation; existing PKCE/callback and scope fixtures. Real owner Passkey exchange remains a device check. |
| Navigation and motion | Native journeys across pages, rapid dock changes, Back, single-click/disabled controls and reduced motion. GPU/frame pacing on a phone is not measured. |
| Google/sign-in | Native success, cancel, late result, account switch and local recovery fixtures; no real Google provider login in this environment. |
| Cache | Bounded readings, profile/origin/account isolation, copied-ciphertext rejection, removal/sign-out cleanup. The cache uses a test cipher in fixtures; hardware Keystore acceptance is separate. |
| Transfer in/out | Windows HTTP fixture upload/download byte checks, API adapter resume checks and staged-upload recovery, plus native failure/retry/reconnect/listing journeys. System document picker and a live VM transfer are not exercised. |
| Permission prompts | Manifest has no broad storage permission; file selection uses document contracts. Phone notifications are requested only after an alert action. Android permission dialogs on hardware remain untested. |
| Header/spacing/organization | Native 320/390/768dp journeys and screenshots; 320dp large-text header preserves touch targets and selector width. Current rendered screens are inspected separately from merely generating files. |

## Verification

- Five native Compose/API journeys replace only the HTTP transport: allowed
  read-only listing, disabled API and retry, denied administration and sign-in,
  denied monitoring and explicit administration approval, expired session.
  Requests are asserted to be GET; these journeys perform no server mutation.
- Rate tests cover measured intervals, every non-measured network state,
  legacy servers, paused samples and disconnected/stale readings.
- Backend fixtures passed: 17 file tests, 9 code-pairing tests and 7 network
  history tests. These are isolated fixtures, not a phone connected to production.
- Independent source review found no issues in the bounded diff. The reviewer
  inspected the two isolated phone-width failure cards. Full Android checks and
  artifact identity are recorded with delivery.

## Remaining acceptance

The Windows transfer setup remains incomplete. The app repair does not enable
file access on the server. No production settings, credentials or services were
changed. Real Passkeys, the system document picker, Tailscale connectivity and
background behavior on a physical phone remain untested here: no phone is
connected and no runnable emulator system image is installed.

The earlier suite primarily exercised preview navigation, native rendering and
API adapters separately. Passing it was insufficient evidence that the actual
phone and configured VM could complete a transfer. The new connected-screen
fixtures improve that coverage without claiming physical-device acceptance.

## Final automated result and artifact

- Checked-in wrapper: `assembleDebug testDebugUnitTest lintDebug` succeeded on the final source.
- 193 Android tests passed; zero failures, errors or skips. This includes 12 Google-entry fixtures, six cache fixtures, four motion cases and the new file/approval/rate cases.
- Lint: zero errors, 58 warnings. Warnings are not represented as a clean-warning result.
- Backend fixtures: 33 passed (17 files, nine code pairing, seven network history).
- Inspected current phone and tablet native renders, including grouped More, Google fallback and administration request. Native screenshots do not prove physical-provider/picker behavior.
- APK: 0.12.3, version code 20, `io.github.mans230.rdpmonitor.dev`.
- SHA-256: `611f76cd6a3eda7fd6fa24cdab41fb7e68f89b6492cb558ecd29f8a9daea15b3`.
- Signature verified; certificate SHA-256 `cdd1ec1a1e1cef1c99b36e174ed5487aaac01e281d1fbd7c2119197e96b4707a` matches the previous development APK.
- Production was inspected read-only. This review performs no merge, deployment, runtime configuration change or service restart.
