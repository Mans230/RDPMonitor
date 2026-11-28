# RDPMonitor Effect UI review APK

This offline review app explores one operator journey. Open Overview to see
what the sample host is doing and when it was last backed up, change the CPU
history window, then open Backups to inspect the last three runs. The chart
reveals the selected window and page changes use a short entrance transition.
Both follow the system reduced-motion preference. The sample values remain
fixed and the app has no network permission.

The layout uses the Android design handoff's dark neutral frames and quiet
navigation. The CPU trace gets the blue accent, and the backup list puts status
and timestamp before archive size. At phone widths the chart and backup summary
stack. The interaction contract is that the selected window updates CPU history
and its peak together, navigation preserves range selection, and sample data is
clearly labeled on both screens.

Effect UI's HTML host runs in a separate Android app with a bundled, local-only
WebView. The module ID is `io.github.mans230.rdpmonitor.effectreview`. Use an
Android System WebView based on Chromium 107 or later.

From `android/`, with the existing Android SDK/JDK setup and Node.js 22.12+
available on PATH:

```powershell
.\gradlew.bat :effect-review:assembleDebug :effect-review:lintDebug
```

From `android/effect-review/web`, with Google Chrome installed:

```powershell
npm ci
npm test
```
