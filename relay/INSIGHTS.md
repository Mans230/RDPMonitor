# VM health insights

The relay measures reporting availability, resource use and active incidents.
The data cannot establish whether Windows was running during a reporting outage.
No estimate triggers an incident or a host action.

## Integration

- Call `fleet_insights.schema(conn)` during SQLite initialization. All functions
  use the caller's transaction. They never commit or run a SQL script.
- Call `observe(conn, owner, vm, row, now)` once per ten-second evaluation,
  including when the latest snapshot is absent, repeated or stale. Use integer
  Unix seconds and the same normalized snapshot as the incident evaluator.
- Set each authorized machine's `insights` to
  `describe(conn, owner, vm, now, status, issues)` using its actual owner,
  contact status and active incident dictionaries. This projection is read-only.
  It performs one key lookup, two bounded coverage aggregates and at most one
  bounded trend query. The output omits identifiers, disk names and incident text.
- Call `forget(conn, owner, vm)` on unlink and local owner rotation. The four
  tables are additive. Older versions ignore them. If rolling back to a version
  that cannot clean them up, purge obsolete machine records before re-enabling.
- Pass the nested JSON object to `GoogleInsights(data)` inside an expanded VM
  card. An absent object from an older relay renders nothing.

## Reading the result

**Health.** A null `score` means the evaluator or readings are stale, contact is
not online, or CPU, RAM or fullest-disk usage is missing or invalid. Otherwise
start at 100. For each resource deduct 5 points at 80%, 15 at 90% or 20 at 95%,
applying only the highest matching tier. Each open warning costs another 10
points and each open critical incident costs 20, including acknowledged or
muted incidents. This counts both current pressure and persistent incidents.
The minimum is zero. `reasons` explains each deduction or the absence of a score.
The thresholds are fixed for comparing VMs and independent of alert rules.

**Reporting.** Each evaluated interval uses the last accepted sample at its
start. Fresh contact counts for up to 45 seconds. The following 45 seconds are
unknown. Silence beyond 90 seconds counts as reporting downtime until the
evaluator observes recovery. Repeated samples never refresh contact. Time
before first contact, evaluator gaps longer than 20 seconds and time since the
last tick remain unmeasured. A backward clock step suspends updates and hides
results until the previous tick time is reached again.

Coverage starts at the later of monitoring start and the first five-minute
boundary inside the past 24 hours. The oldest partial bucket is excluded.
`observed_s` includes reporting and `downtime_s`. `unknown_s` is the rest of the
window. `uptime_pct` is 100 times the reporting fraction of observed time,
or null with no classified time. One short measured interval may yield 100%,
so always show its duration and the unmeasured time.

**Monthly coverage.** The same classification is accumulated by UTC date.
The current date and up to 29 preceding dates yield `month_uptime_pct`,
`month_observed_s` and `month_downtime_s`. Monitoring may have started
partway through the period. No coverage before the first sample is assumed.

**Trends.** Each of `trends.cpu`, `trends.ram` and `trends.disk` uses five-minute
averages of distinct samples in the latest continuous run, up to two hours.
Gaps between samples over 45 seconds, an already stale evaluator reading or
a monitor gap over 20 seconds break continuity. A missing metric resets its
own run. A change in the fullest drive's mount or total size resets disk history.
Stale contact yields an empty trends object.

A least-squares line through bucket means at their mean sample times gives
`rate_pph` in percentage points per hour over `span_s`. It needs three buckets
spanning ten minutes. A conditional estimate of reaching 90% requires six
buckets spanning 25 minutes, a fitted rise of at least two percentage points,
R² of at least 0.85 and a current value within the larger of one point or
20% of the fitted rise from the line. Project from the latest reading and
subtract its age. Suppress expired estimates and forecasts beyond twice the
measured span or two hours, whichever is shorter. This is a linear scenario,
especially uncertain for bursty CPU and memory workloads.

Only `outlook = estimated` carries a positive `eta_s`. Other outcomes are
`unavailable`, `at_limit`, `need_data`, `no_rise`, `unstable` and `too_far`.
Storage per owner and VM is one state row, up to 30 daily totals, 289 coverage buckets and
75 resource buckets, including boundary buckets. No raw sample series is kept.

## Verification

Run `python -B -m unittest -v test_fleet_insights` from the relay directory
using the isolated interpreter. The suite uses synthetic clocks and in-memory
SQLite only. Include `GoogleInsightsTest` in the Android unit test pass to
exercise narrow-screen text, unavailable data, conditional forecasts and
older relays.
