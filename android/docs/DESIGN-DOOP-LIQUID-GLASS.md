# Native design baseline — Doop Liquid Glass

The user identified https://doop.design/c/gijqMaEmV5 as the shipped design and
clarified that the Capy work was design only, not a native Android release.
The Capy conversation requires login in this environment and was not read.
APK 0.12.3 and repair PR #65 use the previous native interface; they are not
evidence of implementing this design. Their functional repairs remain the base.

## Frozen source

Canvas: **RDPMonitor · Android — Liquid Glass**. Frames observed 2026-12-10:

| Screen | Frame | Observed design revision |
| --- | --- | --- |
| Overview | `M3NgiyEtcO` | 16:10:07.992 UTC |
| Bandwidth | `mkOdkHZemH` | 16:10:09.192 UTC |
| Activity | `wHSbBJFyJQ` | 16:10:10.008 UTC |
| Manage | `rgOYguLhKA` | 16:10:10.825 UTC |
| Connect | `jtdOKTwLXB` | 16:11:54.401 UTC |

All supplied frames are 390 × 844. Canvas approval flags were draft; the user's
explicit direction in chat establishes this as the intended implementation
reference. The canvas is read-only for this work. Local frozen HTML/reference
metadata is kept under ignored `.app-studio/design-references/`.

## Native translation

- Dark ground `#121311`, bone ink `#F2F0EA`, muted text `#9A9C94`, accent
  `#E55228`; light ground `#F1EFE9`, ink `#161A19`, muted `#63675F`.
- Geist interface/display type and Geist Mono metadata, bundled with OFL notices.
- 28dp glass cards, 18dp inner tiles and pill controls. Native translucent fills
  and a lit rim recreate the material; no WebView or bitmap of a screen.
- Four root tabs: Overview, Bandwidth, Activity, Manage. Protection and Backups
  remain reachable in Manage, with all additional tools, files, alerts, accounts
  and appearance retained. Navigation, Back and reduced-motion behavior remain
  native.
- Overview: memory-pressure hero, four readings, CPU/RAM chart, with additional
  storage/uptime/backup details below. Resource controls remain in history.
- Bandwidth: billing usage, daily transfer, ledger, then live interval monitoring
  and accounting details. Unknown usage is never replaced by sample totals.
- Activity: recorded event list and current app/process views. The app-specific
  Apps view is retained alongside the reference's Events and Processes.
- Manage: the reference's eight numbered groups; search and additional tools
  remain accessible without removing existing features.
- Connect: private address, explicit requested scope, owner consent, saved
  connections and code pairing. Monitoring remains the default. The design's
  sample Telegram-approval wording does not replace the implemented Passkey
  protocol or grant administration without owner approval.

## Acceptance

Compare current native captures at 320/390/768dp in both themes with the reference.
Exercise all four tabs, nested tools and Back, scope selection/denial/recovery,
Google/local entry, cache isolation and transfer failures. Preserve signing,
app ID and saved preferences. Existing fixture/hardware limits from the repair
report continue to apply; appearance changes do not enable the Windows transfer
service or prove physical-device Passkeys, file pickers or GPU blur performance.

## Delivery verification ? 0.13.0

- Version code 21, `io.github.mans230.rdpmonitor.dev`. Existing data/storage names and signing identity are preserved.
- Full checked-in Gradle wrapper run: `assembleDebug testDebugUnitTest lintDebug` passed. 204 tests, zero failures/errors/skips. Lint: zero errors, 58 warnings.
- New native capture journeys cover all four tabs at 320/390/768dp in both themes plus Connect; 320dp/1.5x font captures cover the root screens and a 100% memory value. Screenshots were inspected, not just generated.
- Independent source/visual comparison covered all five Doop frames and 25 current native captures. Review found a missing file shortcut on empty accounting and question-mark separators; both were fixed with regression checks. Follow-up found no blockers in those fixes, Back-to-caller behavior or large-font layout.
- Native adaptations: current connection/sample state replaces mock status; Monitoring stays the initial requested scope; Apps, file utilities and all additional management tools are retained. Native glass has a subtler rim/glow, and Activity panels fit their contents instead of reserving the reference's fixed empty space. These are not claims of pixel-perfect GPU refraction.
- App font assets include upstream OFL notices inside the APK at `assets/licenses/`; verified in the packaged ZIP. Geist SHA-256: `73894e0448cae90a92b6c2f8732b7bb9acb7b94c418bff559dad4a18e1de9659`. Geist Mono: `d00e590b8eb3a59acc329b2d044fd143ae935090b7da33199ebee27cc7de8196`.
- APK SHA-256: `10a01b4999ea34dc012dd57ab61d2c2e434b7ce1ee5dedcee36222f9ece59ff9`.
- APK signature verified. Certificate SHA-256 `cdd1ec1a1e1cef1c99b36e174ed5487aaac01e281d1fbd7c2119197e96b4707a` matches the preceding development APK.
- Production settings/services are unchanged. Live transfer configuration is still incomplete, and physical Google/Passkey/Tailscale/document-picker/background/GPU acceptance remains unverified.
