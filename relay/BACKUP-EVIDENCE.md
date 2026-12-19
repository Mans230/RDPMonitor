# Windows backup evidence

Evidence collection is opt-in on each Windows machine. Set
`RDPMONITOR_BACKUP_DIR` in the publisher task's environment to the absolute
local backup directory, for example `C:\RDPMonitor\backup`. The monitoring
host uses the same setting for its local sampler. An unset or empty setting
disables collection. Ensure the task sees the new environment when it next
starts. Relative paths and UNC paths are ignored.

Use an administrator-controlled local directory with trusted parent directories
and no junctions, network mappings or symlinks. Local Service needs traversal
and read access only to the evidence files you choose to expose. The worker
replaces files atomically, so verify effective permissions after a new job.
If necessary, provide a protected local mirror with the same relative paths
and just the fields below. Keep the mirror current, including removals.
The source files can contain private text and share links. Avoid granting
access to the entire backup tree, configuration, archives or logs. Neither
sampler changes permissions, writes to the backup tree or starts a backup.

## What counts as evidence

| File under the configured directory | Interpretation |
| --- | --- |
| `logs/last_run.json` | `last_success` is the scheduler's local ISO start time for a successful run. Applies to ZIP and Restic. |
| `control/last_result.json` | A `partial` ZIP result counts as failure at its local `time`, consistent with the scheduler's failure signal. A preliminary `ok` can precede cancellation. |
| `control/progress.json` | A manual record with `state=error` and the worker's exact final message `Finished (error)` or `Finished (partial)` supplies completion time from `updated`. Busy and cancelled jobs also use the error state and are ignored. |
| `logs/last_drill.json` | Only `status=ok` or `status=error` paired with `ts` supplies a restore drill time and boolean outcome. The worker can report an error if no archive was available. |

The reader takes the latest supported failure timestamp. These files are
snapshots. Some scheduled hard failures leave no durable result, and a later
job can overwrite an earlier failure. Missing evidence is unknown. A consumer
should require a newer successful run before resolving a known failure.
Attempts, archive verification, file modification times and worker heartbeats
provide no proof of success or restore. The worker can refresh
`control/status.json` when configuration changes, so its timestamp is ignored.
The scheduler omits UTC offsets. Conversion uses the machine's local time zone,
which can leave an hour ambiguous when clocks change.

## Integration and checks

`windows_account.sample` and the host sampler add `backup_evidence.read()`
as `backup`. The Windows package includes the module in `runtime/Lib`, which
the account installer stages and replaces with the runtime. Include the same
module beside the host relay scripts for installation and rollback. No local
settings or evidence files belong in either package.

Each process caches only the sanitized result for 60 seconds, including an
empty result. Each file is limited to 64 KiB. Missing, unreadable, malformed
or oversized files contribute no evidence. The wire value is null or an object
with nullable `last_success`, `last_failure`, `last_drill` and `drill_ok`.
The relay calls `backup_evidence.validate(body.get("backup"), now)` before
storage and rejects `ValueError` with HTTP 400. Timestamps must be positive
integer Unix seconds through the current time. Drill time and a boolean
outcome must appear together. Unknown fields are rejected. No names, paths,
messages, links or credentials are transmitted by this module.

From the isolated relay source directory, run
`python -B -m unittest -v test_backup_evidence` with the relay interpreter.
The tests override the evidence directory, clocks and Windows metrics and
create temporary synthetic files beside the test module.
