# Advanced monitoring

Open Workspace on Android or Advanced in the Windows fleet viewer. The Windows
viewer reads the local owner's SQLite database without starting collectors.
Use All VMs for comparisons or choose a VM to browse recorded points. Only the
VM owner can request detailed readings and plans. Teammates see a generic
watchdog alert. Keep labels and identifiers non-sensitive in the owner inbox.

## Evidence and privacy

The [history explorer](HISTORY.md) retains resource samples for up to 28 days.
The first hour has finer detail. Previous and Next move between actual points.
Hourly and weekday means use earlier UTC periods. To enable anonymous Remote
Desktop counts and sampled durations, set `RDPMONITOR_RDP_STATS=1` in the
local collector's environment. Gaps interrupt continuity. The collector uses
temporary random identifiers and sends no login names or session numbers.

See the [inventory guide](INVENTORY.md) for collection limits and examples.
Set `RDPMONITOR_INVENTORY=1` in a collector's environment to enable local
inventory. It refreshes every five minutes and becomes stale after 15 minutes.
It reads machine-wide software entries, cached Windows Update results,
restart status, disk health and available temperatures. A thermal zone may
cover several components. Missing readings mean unknown. Updates are never
installed. Selected certificates generate warnings at 30 days and on expiry.

* `RDPMONITOR_INVENTORY_APPS` accepts up to 32 exact display names separated
  by vertical bars. Custom entries appear as numbered slots. Keep slot order
  stable. Other entries outside the built-in list contribute only to a count.
* `RDPMONITOR_INVENTORY_CERTS` accepts up to eight comma-separated 40-digit
  hexadecimal thumbprints in the local machine's Personal store. Only expiry
  times and missing results leave the collector.

Configure the [watchdog](APP-WATCH.md) separately on each computer.
[Local recovery](WATCH-RECOVERY.md) requires a separate policy. Optional
observations require the updated publisher there. Older publishers still
supply ordinary resource history. A publisher omits optional sections that
would take its HTTPS request over 16 KiB. Check the observation time for each
source even when the VM is online. If a relay rejects a reading with diagnostics
as invalid or oversized, the publisher retries that reading once without them.
Upgrade the relay before updating publishers to keep all diagnostic fields.

## Planner and Android workspace

The [planner](PLANNER.md) saves monthly subscription and storage estimates in hundredths,
with separate totals by currency. Renewal dates use UTC. Blank amounts are
unknown. Checklist timestamps are manual confirmations and are distinct from
backup and restore drill results. Reload after a conflicting edit. The private
assistant matches short English questions to five topics on the device and
summarizes the loaded fleet report. It cannot infer an outage cause, send a
question externally or perform an action.

Search covers the loaded report and saved shortcuts. Data saver slows
foreground polling. The optional widget uses cached counts. Enabling app lock
hides its readings. Offline readings are session-bound, encrypted aggregates
valid for 24 hours. Review sanitized reports before sharing them.

## Rollback

Keep the previous source, Windows archive, proxy route list and a consistent
database checkpoint. The new tables are additive. Older code ignores them.
On re-upgrade the relay removes orphaned readings and plans. Reverting the
app alone leaves the Windows collectors running with their local settings.
