# Independent relay heartbeat watch

This optional Python process runs on a **second host** with its own power,
network path and operator notification channel where possible. It receives
pulses from one or more monitoring relays. It has no Google, Android, Telegram,
Windows management or production database integration. Nothing starts it
automatically. The normal relay works without it.

## Private configuration

Use the relay's Python environment or an independent Python 3.11+ environment
with the same Waitress pin (3.0.2). Only Waitress and the standard library are
needed at runtime. Keep the UTF-8 JSON file, SQLite database and journal files
outside source, packages, sync folders and served directories. Give the
watcher identity read access to the config and write access to its own private
local data directory. Restrict other access to trusted administrators.

Example with deliberately invalid placeholders and an absolute database path

```json
{
  "database": "/var/lib/offline-watch/watch.sqlite3",
  "port": 8765,
  "status_token": "<separate random status token>",
  "webhook_url": "https://channel.invalid/events/<operator channel secret>",
  "hosts": {
    "relay-a": {
      "token": "<random pulse token A>",
      "grace_s": 180,
      "first_grace_s": 600
    },
    "relay-b": {
      "token": "<random pulse token B>"
    }
  }
}
```

* Generate each token independently using Python's `secrets.token_urlsafe(32)`
  in a private provisioning process. Write it directly to the protected settings.
  Tokens use 43 unpadded URL-safe characters. Format checks cannot prove randomness.
  Use the channel provider's own secret HTTPS URL, without userinfo or a fragment.
* Use opaque, non-sensitive labels of 1–32 lowercase letters, digits, underscores
  or hyphens starting with a letter or digit. The webhook receives these labels.
  The port and two grace periods shown above are defaults. Each grace period
  accepts integer seconds from 90 to 86400.
* On Windows use an absolute path such as `C:/Private/Watch/watch.sqlite3`.
  Run one instance per database using `python -B offline_watch.py PRIVATE_CONFIG_FILE`
  with the file path as its only argument. Supervise it separately. The CLI
  suppresses request and transport logs and gives generic startup errors.
* Waitress binds only to `127.0.0.1`. Put a private TLS reverse proxy on the same
  host with a certificate trusted by the senders. Restrict ingress to the relay
  network or identities. Forward only empty POSTs to the exact raw pulse paths,
  preserving path and method. Reject rewrites, queries, alternate encodings and
  bodies. Disable redirects, request logging, error captures and tracing for
  these URLs and credentials at every hop. Keep the status route local.
* In each relay's existing protected Google configuration set `health_heartbeat_url`
  to `https://watch.private.example/pulse/<that relay's token>`. The existing
  sender posts an empty body about once a minute while evaluation is fresh.
  No new sender module or application route is needed. A valid POST returns 204
  after SQLite commits. Unknown paths or credentials get an empty 404. The
  server may reject bodies with 413. Database errors return 503.

## Detection and reporting

The watcher evaluates at startup, every five seconds and before recording each
pulse. Timestamps are Unix seconds from the watcher. An on-time first pulse
quietly establishes contact. Later pulses refresh the deadline. The first
pulse after a missed deadline records both transitions even between sweeps.

| State | Start | Webhook kind | Event `duration_s` |
| --- | --- | --- | --- |
| waiting | First configuration | None | — |
| unconfirmed | Initial wait reaches `first_grace_s` | `missing_first` | Initial wait |
| online after unconfirmed | First pulse | `first_contact` | Time unconfirmed |
| offline | Last contact plus `grace_s` | `outage` | Prior online interval including grace |
| online after offline | Next pulse | `recovery` | Time past the missed deadline |

Use authenticated `GET /status` on loopback with `Authorization: Bearer <status_token>`.
The response is read-only, uncached JSON containing `now`, `evaluated_at`,
`evaluation_stale` and `hosts` keyed by label. Treat state as cached if the last
sweep is over 15 seconds old or in the future. Reads never trigger a sweep.
Each host reports `host`, `state`, `since`, `duration_s` in that recorded state,
`last_contact`, `uptime_s` for the current fresh online interval and
`last_outage_s` for the most recent completed outage. Unknown times are null.
`delivered_at` is the last successful webhook time. `pending` counts queued
events. `failures` and `next_attempt_at` describe the oldest pending event.

The separate operator webhook accepts HTTPS POST with JSON fields `id`, `host`,
`kind`, `at` (transition time), `last_contact` (prior pulse or null) and
`duration_s`. It must return 2xx. The client uses certificate verification,
a five-second socket timeout and no redirects. A single worker retries failed
events after 15, 30, 60 seconds and so on up to 900 seconds, preserving order
per host. Other hosts remain eligible during backoff. Each transition queues
once in the same transaction as the state change. Delivery is at least once
while retries can proceed. Deduplicate using the stable `Idempotency-Key`
header, equal to `id`, in case a response or local commit is lost.

## Limits and changes

Missing pulses can mean a stalled evaluator, path or proxy failure, lost
power, or a watcher interruption. The watch cannot establish a shutdown,
measure OS uptime or confirm public endpoint or VM health. Time in state
includes any observer downtime. Keep the clock synchronized. Monitor the
watcher and free disk space independently. Failed deliveries remain queued
without an expiry. A slow channel delays other sends, and acceptance by the
webhook cannot confirm human receipt.

Checkpoint the private config and database with the watcher stopped before
changes. Restart to reload. Existing labels retain state, deadlines use the
configured grace, and pending deliveries go to the configured channel.
Rotate a compromised token at both ends. Removing a label hides it and pauses
delivery while retaining its data. Reusing the label resumes its prior state
and queue. Use a fresh label for a different relay. To disable, remove the
sender settings and retire the watcher together. Restoring an old database
can replay events or omit newer ones.

## Synthetic verification

From the isolated source snapshot root with temporary storage under ignored
`test-runtime`, use the relay environment (including Werkzeug) and run
`python -B -m unittest discover -s relay -p test_offline_watch.py -v`.
The suite uses temporary SQLite files, fake clocks, in-process WSGI requests,
mocked listener startup and intercepted HTTPS. It covers distinct hosts,
credentials, delayed first contact, deadline races, restarts, persisted retries,
recovery duration, transaction failures and stale evaluation. It requires no
live configuration, socket listener or sends. Private routing, certificates,
process supervision and operator receipt need separate acceptance.
