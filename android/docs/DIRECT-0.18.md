# Direct 0.18.0 · build 31

The approved phone opens Direct. Linked VMs uses the Google account and the existing VM directory. After a successful pairing the app opens the VM ID returned by the bridge. The overview, bottom navigation and chart components are shared. Back returns to the VM directory. Returning to Direct requires no additional Google approval.

| Tab | Linked Windows VM | Direct feed |
|---|---|---|
| Overview | Current readings followed by trends, storage, sessions and uptime | CPU, memory, storage, uptime and local chart samples |
| Bandwidth | Selected VM’s measured intervals and rates | Link to choose the corresponding bridge VM |
| Activity | Selected VM’s incidents and timeline | Link to choose the corresponding bridge VM |
| Manage | History, disks, inventory, watchdog, settings, backup evidence, health and fleet tools | History, disks, linked tools and private connections |

The bridge publishes monitoring data. It does not carry an authenticated private-panel session. To use files, backups or remote operations, choose **Private server connections**, verify the private server address and approve administration in the external browser. A similar name or an existing Google session never selects a private server automatically.

When the old publisher has been retired, use **Linked VMs**. Never reuse a new host’s certificate for the old feed. Keep the approved phone’s application data and signing identity intact. Push requires separate Firebase provisioning as described in `../../relay/PUSH.md`.

## Local validation

Use the existing private build environment and the same signing identity. From the Android directory in PowerShell:

```powershell
.\gradlew.bat --offline '-PdirectPhone=true' '-PgoogleOnly=true' '-PversionName=0.18.0-direct' '-PversionCode=31' assembleDebug testDebugUnitTest lintDebug
```

Inspect `app/build/reports/app-journeys` at 390 and 768 dp. The two-machine journey opens each VM, checks the overview reading, changes tabs, verifies event isolation and checks the watchdog target. `DirectPerformanceTest` times selected JVM operations using equivalent inputs. Do not extrapolate these timings to phone performance.

## Device acceptance

Use a spare test device and isolated test services to compare two signed, same-configuration builds. Avoid downgrading or clearing the approved phone. Record the median and 95th percentile of at least 20 cold launches to a verified reading, 20 switches to a fully rendered target view and 20 refreshes to a newly drawn chart. Compare identical fixtures, display refresh rate, network and power settings. The 2× goal requires the median after time to be at most half the baseline in each category. Verify the callback after biometric approval, interrupted file transfers, widget, lock, background return and real GPU rendering separately.
