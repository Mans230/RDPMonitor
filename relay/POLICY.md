# VM settings

The Google relay stores these preferences per owner and VM in its existing SQLite
database. They control fleet organization, custom monitoring and notification
delivery. There is no action or command field. Keep credentials and personal
data out of labels and tags. Labels remain visible in retained versions.

## Android

Open VM settings from fleet health. The editor uses the signed-in session and
the host's clock. Press **Save** to submit changes across all tabs. Leaving the
editor with unsaved edits asks before discarding them. Stopping the activity
clears the editor, including unsaved edits. Returning fetches the latest saved
version. A failed or interrupted write never retries automatically. Reload to
check what the relay accepted.

* **Organize** sets an optional alias, group, favorite, up to eight tags, and VM
  notifications. Clearing the alias shows the linked name. Push also requires
  device enrollment.
* **Rules** offers one custom rule each for CPU, RAM and the fullest disk.
  The preview simulates a constant reading held for the selected time. It
  runs locally and changes neither incidents nor saved settings. Built-in
  monitoring remains enabled.
* **Maintenance** adds up to eight separate one-time windows. Choose Start
  now or enter local time in 24-hour format, choose a duration, add the window
  and save. Ambiguous or nonexistent local times are rejected. The start is
  inclusive and the end exclusive. Removing a window and saving cancels it.
  Clear ended windows to make room. Incident recording continues while muted.
* **Versions** shows saved snapshots, timestamps and restore origins. Review
  the settings before confirming a restore. Original absolute maintenance dates
  are preserved, so an ended window stays ended. Restoring a currently active
  window can pause delivery again. Restoring settings never rewinds incidents.

## HTTP contract

Use the existing pinned origin, proxy and bearer token. No query parameters.
Only the VM owner can access these settings. Only the configured primary owner
can access `local`. Team grants do not grant settings access.

`GET /google/policy` returns `now` and an array named `machines`. Each entry
has `id`, `alias`, `group`, `favorite`, `tags`, `notifications`, `maintenance`
and `maintenance_until`. The latter is null outside active maintenance.

`POST /google/policy` accepts JSON of at most 16 KiB. All times are Unix
seconds and durations are integer seconds. Use one of these bodies.

```json
{"op":"read","vm":"local"}
```

```json
{
  "op":"save",
  "vm":"local",
  "base":0,
  "policy":{
    "alias":"Build",
    "group":"Lab",
    "favorite":true,
    "tags":["nightly"],
    "notifications":true,
    "windows":[],
    "rules":{
      "cpu":{
        "enabled":true,
        "severity":"warning",
        "threshold":80,
        "duration":60,
        "recovery":70,
        "recovery_duration":30
      }
    }
  }
}
```

```json
{"op":"restore","vm":"local","base":1,"version":0}
```

The response contains `now`, `vm`, the original `name` and newest-first
`versions`. Each version has `version`, `at`, `restored_from` and the complete
`policy`. Version zero represents the initial defaults and has no timestamp.
The relay retains the latest 20 versions, including defaults until displaced.
A save replaces all settings. A restore copies the selected stored snapshot
into a new version. Identical settings are a no-op. Both operations require
the current version in `base`. Stale edits return 409. Unknown VMs, other
owners' VMs and missing versions return 404. Invalid settings return 400.

Aliases and groups accept up to 64 and 32 printable characters respectively.
Tags are case-insensitively unique, comma-free printable strings up to 24
characters. Windows are objects with `start` and `end`, each lasting up to
seven days and starting at most 366 days ahead. A newly added window must
still have time remaining.

## Evaluation and cleanup

Rules use only `cpu`, `ram` and `disk`. Severity is `warning` or `critical`.
Opening requires usage at or above the threshold (1–100%). Recovery requires
usage at or below a lower threshold (0–99%). Each hold time ranges from 0 to
86,400 seconds. Zero takes effect on the first qualifying fresh sample.

The evaluator stores timers and active state in the same transaction as the
incident changes. Repeated, future and stale readings cannot advance a timer.
Missing measurements and sample gaps over 45 seconds break continuity. No
missing value resolves an incident. Changing a rule resets that metric's
timers and closes an existing custom incident at the next evaluation, even
offline. Other settings preserve timers. Custom incident kinds are
`custom_cpu`, `custom_ram` and `custom_disk`. The delivery worker checks
notification and maintenance settings independently of rule evaluation.

Call `install(app, config, database, account, clock)` before starting the fleet
worker. Use `read(conn, owner, vm, now)` for the summary, call
`evaluate(conn, owner, vm, row, now, check)` on each tick, and call
`forget(conn, owner, vm)` in the unlink transaction. Changing the primary
owner purges the former local VM's settings at installation.

Synthetic coverage lives in `test_fleet_policy.py`. Android checks are in
`GooglePolicyTest` and `GooglePolicyJourneyTest`. Include both in the Android
test run and verify a local-time window and restore on a device.
