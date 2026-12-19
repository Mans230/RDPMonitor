# Windows inventory

Open **Workspace → Inventory** for the selected VM on Android or **Advanced →
Inventory** in the Windows viewer. Only the owner can inspect the details.
The phone can also find this view by searching for certificates or software.

## Choose local readings

Set `RDPMONITOR_INVENTORY=1` in the environment of the collector on each
computer you want to monitor. Omit it to disable future scans. The publisher
and relay host have independent environments. A collection runs in the
background at most once every five minutes. Allow time for the first scan.

* The collector reads both machine-wide uninstall registry views. Built-in
  products use standard names. To track additional products, set
  `RDPMONITOR_INVENTORY_APPS` to up to 32 exact display names separated by
  `|`, for example `Example Editor|Example Worker`. Those two products
  appear as Local app 1 and Local app 2. Keep the order stable.
* For certificate reminders, `RDPMONITOR_INVENTORY_CERTS` takes up to eight
  distinct 40-digit hexadecimal thumbprints separated by commas. The
  collector searches the local machine's Personal store. It sends expiry
  times in slot order and keeps thumbprints on the VM. An absent or
  ambiguous match leaves that expiry unknown.
* Windows Update uses its local cache and excludes hidden updates and
  drivers. A zero count only describes the cache. Restart status comes
  from Windows Update. No update is installed.

## Interpret results

Readings expire after 15 minutes. A loss of fresh VM contact also makes
current state unknown. A failed software scan leaves the displayed list
unknown. The relay keeps one previous successful list to detect changes on
the next successful scan. The timeline lists up to five changes per scan
and counts additional changes. A version is unknown when multiple versions
are present or the registry value is ambiguous.

Certificate warnings start at 30 days. Expired selections and unhealthy
disk reports produce critical incidents. The hottest available disk at
60 °C or above and thermal zone at 90 °C or above trigger warnings.
Virtual disks and missing sensors limit what the collector can establish.
An unavailable sensor supplies no recovery evidence.
