# Windows application and service observations

The watchdog is off by default. An administrator can create `app-watch.json`
beside `windows_account.py` on a publisher or beside `google_monitor.py` on
the relay host. The packaged publisher loads the module from `runtime/Lib`
and reads settings from the install root so runtime replacement preserves them.
Keep the file outside the package, source tree and download directory.

Use the protected local installation directory. Only administrators and
SYSTEM should be able to write or replace the file. Give Local Service read
access. Keep all parents trusted, avoid mapped drives and verify permissions
after replacing settings. The reader relies on the installation ACLs. It
rejects UNC paths, reparse points in the path, hard-linked files and files
over 16 KiB. It never writes settings or runs commands. Any recovery policy
is separate and requires its own opt-in.

## Example local settings

```json
{
  "enabled": true,
  "items": [
    {
      "id": "jobs",
      "label": "Background jobs",
      "type": "app",
      "name": "ExampleWorker.exe",
      "cpu_pct": 35,
      "memory_mb": 768
    },
    {
      "id": "queue",
      "label": "Queue",
      "type": "service",
      "name": "ExampleQueue"
    }
  ]
}
```

Save UTF-8 JSON with one to eight items. Set `enabled` to false or remove the
file to disable collection. Settings and samples, including absence, are
cached for 30 seconds. Missing, unreadable or malformed settings disable the
whole list. Duplicate keys, duplicate IDs and extra fields are invalid.

* Choose a stable, opaque `id` for each target with 1–32 lowercase ASCII
  letters, digits, hyphens or underscores, starting with a letter or digit.
  Give a replacement target a new ID to keep its incident history separate.
* Use a public `label` of 1–32 letters or digits with optional spaces, hyphens
  and underscores. Start with a letter or digit and omit trailing spaces.
  The label content must fit 192 ASCII-escaped JSON bytes. Both ID and label
  travel to the relay. Keep personal names, credentials and paths out of them.
* The local `name` is the exact executable basename including `.exe` for
  apps, or the internal Windows service name for services. Use 1–128
  characters starting with a letter or digit. Letters, digits, internal
  spaces and `._$()-` are supported. Paths, arguments and wildcards are
  unsupported. The module sends no target names, PIDs or command lines.
* Both budgets are optional positive numbers. CPU is a percentage of total
  logical CPU capacity up to 100. Memory is resident working set in MiB
  up to 1,073,741,824. A measured value strictly above either configured
  limit sets `over_budget`. The watchdog applies no resource limits.

## Interpreting a snapshot

`app_watch.read()` returns `None` when disabled or unavailable. Otherwise
it returns `at` (integer Unix seconds) and `items`. Each item has `id`,
`label`, `type`, `status`, `uptime_s`, `cpu`, `memory_mb`, `exits`, `growth`
and `over_budget`. The payload fits 3,500 compact JSON bytes. Repeated reads
with the same timestamp are one observation. The relay can call
`app_watch.validate(value, now)` without touching Windows or local settings.
It returns a detached snapshot or `None` for null and raises `ValueError`
for invalid data, including future timestamps and samples over 90 seconds old.
Stopped targets can also report `downtime_s`, measured from the first
consecutive stopped observation. An unknown status or long gap resets it.

* Apps match case-insensitively across sessions. A visible match establishes
  `running`. Only a complete scan with no matches establishes `stopped`.
  Otherwise status is `unknown`. With incomplete enumeration or more than
  128 matches the group measurements are unavailable. A complete group
  reports the oldest process uptime and combined CPU and RSS. Shared pages
  may count more than once.
* Services report `running` or `stopped` from Windows. Missing, inaccessible,
  paused and transitional services are `unknown`. A running service can
  lack an accessible PID. Measurements refer to the hosting process and
  can include other services sharing it. Its uptime may predate the service.
* Unavailable measurements are null. CPU uses the difference in process
  CPU seconds across two samples with the same PIDs and creation times.
  The first reading, a changed group or a gap over 90 seconds has no CPU
  rate. CPU and memory are rounded to two decimals. A false flag means
  no positive evidence. Missing measurements cannot prove recovery.
  When only one counter is available and it covers the only configured
  limit, the publisher includes `budget_checked: true`. The relay can then
  resolve a budget incident without waiting for the unrelated counter.
* `exits` counts observed interruptions in the trailing hour. A transition
  from running to stopped or a complete replacement of the process group
  counts once. Partial worker turnover, repeated stopped samples, unknown
  status and gaps over 90 seconds add no interruptions. Sampled transitions
  cannot establish crash causes, exact downtime or every short outage.
* `growth` requires at least five minutes of nondecreasing resident memory,
  five increases and a gain of at least 64 MiB **and** 25% over the rolling
  baseline. A drop, missing reading, group change or gap over 90 seconds
  resets the trend. This signal alone cannot establish a leak.

All observation history is bounded and in memory. Restarting the sampler,
disabling collection or removing a target clears its history.

## Optional local recovery

See [Recovery history](WATCH-RECOVERY.md) for the meaning of each outcome.

Monitoring alone never starts a service. Recovery also requires the local
collector environment flag `RDPMONITOR_WATCH_RECOVERY=1`, a protected
`watch-recovery.json` beside the watch list, and a pre-created
`watch-recovery.state.json` initialized once with
`{"attempts":{},"history":[]}`. Grant the collector write access only to
that state file. Keep the directory, settings and code administrator-owned.
Preserve the ledger across repairs. Do not reset it to retry a failed start.

For the example targets, this local policy permits one service start request
per rolling day and records a Windows event for a stopped desktop app.

```json
{
  "enabled": true,
  "services": {"queue": "ExampleQueue"},
  "notify_apps": ["jobs"],
  "cooldown_s": 1800,
  "attempts_per_day": 1
}
```

Only explicitly selected ordinary Windows services are eligible. The service
name must match the watch list. The local identity needs permission to query
and start that service. Desktop apps require manual reopening. No remote
policy or command is accepted. A reservation consumes an attempt even if its
outcome is unknown. The cooldown is 300 to 86400 seconds and the rolling
daily cap is one to three attempts per target. The last eight outcomes can
appear with a later reading. Confirm recovery from a new running observation.

## Synthetic checks

Run `python -B -m unittest -v test_app_watch` with the relay interpreter from
the isolated relay directory. Tests replace settings I/O, clocks and the
entire psutil provider. No Windows process or service is queried or changed.
