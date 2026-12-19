# VM history and Remote Desktop observations

## Integration

Ship `vm_history.py` with both Windows samplers and the relay. It uses only
the standard library. The optional collector gates RDP sampling on
`RDPMONITOR_RDP_STATS=1`. No RDP data is needed for resource history.

- `sessions()` returns a JSON-compatible dictionary with Unix seconds `ts`
  and two arrays of random 16-digit lowercase hex aliases, `active` and
  `disconnected`. The two arrays together hold at most 56 entries. The
  dictionary fits in 1,200 bytes even with Python's default JSON spacing.
  An empty pair of arrays means zero observed RDP sessions. A missing
  observation is `None`.
- `validate(value, now)` returns a normalized copy or `None` and raises
  `ValueError` on invalid fields, duplicate aliases or timestamps outside
  the 45-second freshness and 10-second positive skew limits. It clamps
  accepted positive clock skew to the relay time. Keep this payload in the
  optional frame only. Exclude it from overview, team, logs and alerts.
- Call `schema(conn)` during SQLite initialization. Call
  `observe(conn, owner, vm, row, now)` every ten seconds with a normalized
  reading, including `row["rdp"]` when available. Pass missing or stale rows
  through so that the evaluator can break session continuity and prune data.
- The owner-authenticated `POST /google/tools` handler checks exact VM
  ownership first, including the configured local owner. No team grants.
  Use `describe(conn, owner, vm, now, at=None)` for the nested `history`
  object. Read inside a single transaction for a consistent snapshot.
  The module only knows the owner and machine supplied by the caller.
- Call `forget(conn, owner, vm)` on unlink and local owner change. These
  functions leave commit and rollback to the caller. The three
  `vm_history_*` tables are additive. Older versions ignore them. If a
  rollback spans an unlink or owner change, clear the former owner's rows
  before enabling history again.

## History and comparisons

All times are Unix seconds. Omit `at` for the newest stored point, which may
be old. An explicit `at` must be a positive integer no later than `now`. The
response carries both values. The selected `snapshot` is the last reading at
or before the requested second, less than ten seconds earlier. Otherwise it is null
and `previous` and `next` lead to the closest actual readings on each side.
These links skip a matched point. Each `jumps` value (hour, day, week) is
an actual timestamp at most 299 seconds before the corresponding offset
from the current selection, or null. The Android explorer requests the
exact offset when there is no nearby point. `select(null)` resumes latest
mode. Render `GoogleHistoryExplorer(data, select)` inside a scrolling column.

- Store fresh, strictly increasing samples for one hour and retain the
  first point per UTC five-minute interval for 28 days. Pruning runs on
  minute changes during evaluation. No interpolation, carry-forward or
  zero substitution. A clock rollback hides the report until the relay
  catches up. With ten-second evaluations this costs roughly 8,500 points,
  at most 673 UTC hourly aggregates and one continuity row per owner/VM.
- The snapshot includes `ts`, CPU, RAM and fullest disk usage in percent,
  uptime in seconds and download/upload rates in bytes per second. It
  excludes hostnames, volume names and the older general login count.
- `baselines.hour` compares the selected UTC hour to the same hour on
  earlier dates. `baselines.weekday` compares the whole weekday on previous
  dates with the same day of week. Each resource has a sample-weighted
  `mean` and `samples` count. Missing resources contribute nothing and a
  zero count gives a null mean. Only retained hours preceding the selected
  period contribute. Older snapshots can have less comparison data.
- One read uses indexed point lookups and at most 672 preceding hourly
  rows. Only the selected point, its comparisons, navigation times and
  session statistics leave the relay. The response has no unbounded
  strings or arrays and remains below 80 KB.

## Session evidence and limitations

The Windows sampler uses [WTSEnumerateSessionsW](https://learn.microsoft.com/en-us/windows/win32/api/wtsapi32/nf-wtsapi32-wtsenumeratesessionsw)
on the local server. It examines only [active and disconnected states](https://learn.microsoft.com/en-us/windows/win32/api/wtsapi32/ne-wtsapi32-wts_connectstate_class)
outside session zero. Its sole [session information query](https://learn.microsoft.com/en-us/windows/win32/api/wtsapi32/nf-wtsapi32-wtsquerysessioninformationw)
is [WTSClientProtocolType](https://learn.microsoft.com/en-us/windows/win32/api/wtsapi32/ne-wtsapi32-wts_info_class)
for RDP protocol 2. It never dereferences station names or requests
usernames, addresses, client names or logon records. Query failures,
unsupported hosts, over 128 enumerated slots, over 56 RDP sessions or
a 250 ms timeout yield no observation. A single outstanding native call
blocks new calls until it finishes. Visibility depends on Windows query
permissions and the protocol reported for disconnected sessions.

A raw Windows session ID stays in the sampler process. A random alias
lasts while that ID remains visible. A disappearance, failed enumeration
or process restart can break the sequence. ID reuse between polls can
be indistinguishable from continuity. Only the latest continuity row
retains aliases at the relay. Stored points and responses omit them.
Order within a state is by descending observed duration and disconnects.
Row numbers on the phone are local to the displayed point.

The optional frame has its own clock. A usable observation must be no
later than the resource reading and within 20 seconds of it. Missing,
repeated or invalid samples and intervals of 20 seconds or more break tracking.
`snapshot.rdp` includes the observation time and two lists of pairs
`[observed active seconds, observed disconnects]`. Time accrues only for
the same alias active at both ends of a measured interval. A disconnect
requires that alias to move from active to disconnected. A disappearance
has no known cause. Short sessions and transitions between polls can be
missed. These are sampled observations, unsuitable for billing or auditing.

`sessions` summarizes the selected UTC hour through the point plus up to
23 previous retained hours. It includes `since`, peak active concurrency
`peak`, measured interval time `observed_s`, combined active session time
`active_s` and `disconnects`. Intervals belong to the hour of the ending
reading and can cross its boundary by a few seconds. Concurrent sessions
can make combined time exceed measured time. The summary is null with
no observations. A single observation can establish a peak but cannot
establish elapsed time. The selected point freezes its partial hour to
exclude subsequent observations.

## Synthetic checks

From the isolated relay directory run the designated Python interpreter
with `-B -m unittest -v test_vm_history`. Fixtures use in-memory SQLite
and fake ctypes buffers. They never call Windows WTS or read local settings.
The Android tests use synthetic JSON and a scrolling Compose host. Android
compilation, journeys and lint belong to the linked build phase.
