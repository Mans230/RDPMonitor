# Combined APK review, 2026-12-01

This candidate builds from `p0-integration` at `88f1f51`, which already includes
the native monitoring work from PR #58 at `55ea327`. It adds the compatible
diagnostic and paused-sample fixes below. PRs #59?62 have since merged upstream; their compatible behavior is reconciled here. This delivery does not merge #58 or #63.

| PR | Reviewed change | Candidate disposition |
| --- | --- | --- |
| [57](https://github.com/Mans230/RDPMonitor/pull/57) | Draft motion-preview studio | Keep separate. The preview studio is outside the functional APK scope. |
| [58](https://github.com/Mans230/RDPMonitor/pull/58) | Compact native UI, code pairing, scoped transfers, live history, icons, backup and updater reliability | Included through the P0 base. |
| [59](https://github.com/Mans230/RDPMonitor/pull/59) | Unreadable crash-dump folder handling | Included; remaining locations can still be scanned. |
| [60](https://github.com/Mans230/RDPMonitor/pull/60) | Sampler age/staleness and live pairing toggle | Included, preserving code-pairing capability fields, alert projection and measured network history. |
| [61](https://github.com/Mans230/RDPMonitor/pull/61) | Poll after the first failed read; decouple minute history | P0 already implements session-driven polling and a separate history cache. Retain its single poller and 60-second retry ceiling; port recovery of the automatic connection screen. |
| [62](https://github.com/Mans230/RDPMonitor/pull/62) | Display a paused server sample | Included with strict boolean decoding and one paused banner. Paused rates are not presented as fresh. |
| [63](https://github.com/Mans230/RDPMonitor/pull/63) | Local owner and pairing, monitoring scope, encrypted cache, opt-in phone alerts, release signing pipeline | Candidate base; reviewed separately from the older independent fixes. |

## Integration corrections

- Keep `mobile_pairing_supported`, `mobile_code_pairing` and the disabled-pairing
  hint together in `/health`.
- Preserve live CPU/RAM samples, measured network intervals and the alert-status
  projection while adding sampler-age fields.
- Propagate a paused server sample into the app's stale-reading state. Show a
  paused-server banner instead of claiming the connection was interrupted or
  duplicating notices.
- When the first read fails, close only the automatically shown connection form
  after recovery. Keep a server chooser opened by the user under user control.
- Isolate the HTTP fixture's state-file path so pairing tests cannot reload
  settings from the checkout. Update the disabled-pairing response assertion for
  the new hint field.

## Checks

- Combined Python suite: 466 tests passed with no skips.
- JavaScript helper suite: 38 tests passed.
- Android JVM suite: 182 passed, zero failures, errors or skips, including AppJourneyTest.
- `assembleDebug`, `testDebugUnitTest` (including AppJourneyTest), and `lintDebug` passed after the review fixes; lint reports zero errors and 56 warnings. The same full Gradle checks passed again after final baseline reconciliation.
- Installed the already-pinned optional `qrcode==8.2` test/runtime dependency to
  exercise actual QR output. No production configuration was copied or changed.
- PR #58's failed CI artifact shows HTTP 429 from Maven Central while fetching
  Robolectric's Android SDK jar. The failed classes did not reach app assertions.
  A retry was requested; this does not establish that the retry passed.

The APK remains the existing `.dev` application with its established signing
identity. The release-signing pipeline is implemented, but no production release
key or disposable test-key APK is being distributed as this upgrade.

## Separate local work

The older root checkout has four uncommitted web-console edits and an untracked
Effect UI per-core bundle/frontend. Its component test passed. The existing
suite updater does not package its nested `webconsole/assets/` bundle, so those
experiments are preserved and excluded from this candidate. The `develope/`
mirror, local package installation and empty untracked `27` file are not native
APK inputs.

## Acceptance limits

These are source and fixture checks. Real phone pairing, Android notification
permission and background scheduling, the system file picker, and live VM
transfer/monitoring require physical-device acceptance and the matching deployed
backend. This review/build performs no production rollout or bot restart.

## Final review corrections

The independent review findings were checked against the combined source. The alert-status route precedes the general stats route; automatic connection recovery and a single paused-sample notice are preserved. Added an HTTP regression using a real fixture monitoring session for the alert-status projection.

Diagnostics requires administration. Encrypted snapshot authentication binds account namespace, profile and origin; copied ciphertext from another account is rejected, and the final reduced payload still obeys the cache-size cap. Disconnected live readings have distinct wording from cached readings. Private-enable defaults pairing on, including reconfiguration, with an explicit opt-out. Custom DNS syntax alone is not evidence that an origin is private.

The latest #58 merge is included without adding its older polling loop. Its history API now preserves 401 as SignInRequired, and the sampler/live-telemetry regression is retained. Merge #58 before #63. The draft #57 and unpublished web-console experiment remain separate.

## Delivered artifact

Android 0.12.2, version code 19, development application ID `io.github.mans230.rdpmonitor.dev`. APK SHA-256: `2b3bed50a163eda90d29b2584af86aecef59ec8fad9ff11c63e65aaccee25684`. APK signature verified; signer certificate SHA-256 `cdd1ec1a1e1cef1c99b36e174ed5487aaac01e281d1fbd7c2119197e96b4707a` matches the previous development APK. Phone 320dp overview and tablet 768dp Protection screenshots inspected. All 31 locked runtime dependencies match. Remote CI must pass on the pushed head before merge readiness is claimed.
