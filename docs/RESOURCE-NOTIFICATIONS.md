# Resource notifications

CPU and RAM share one incident. A normal warning must persist for 120 seconds;
danger and critical thresholds notify immediately. A higher severity notifies
immediately, while a lower severity does not create a fresh notification.

The incident closes only when both resources stay at least five percentage
points below their respective warning thresholds for 180 seconds. A brief dip
does not reset notification timing. Recovery is sent once, only for an incident
that produced a notification, with duration and peak CPU/RAM readings.

An unchanged elevated severity can remind at most every 30 minutes (or the
configured alert interval, if longer). Spike context is combined with threshold
notifications. Standalone spikes retain their existing cooldown. Muting retains
its existing behavior. Incident state resets when the monitor restarts.

Threshold percentages remain user-configured; the policy does not raise them
automatically. For example, RAM bouncing between 48% and 51% with a 50% warning
limit no longer produces alternating warning and recovery messages.

## Phone alert status endpoint

The private panel exposes `GET /api/stats?view=alert-status` for the phone's
background alert checks. It is authenticated by the existing panel session and
covered by the existing monitoring read scope; no new scopes were added.

The reply is a narrow, read-only projection of the panel's live sampler plus
RDPMonitor's `config.json` policy — never the raw config:

```json
{"version": 1, "now": 1700000000, "ts": 1699999997,
 "cpu": 31.0, "ram": 62.5, "disks": {"C:\\": 91.5},
 "policy": {"cpu": 60, "ram": 70, "danger": 85, "critical": 95, "disk": 90},
 "muted": false}
```

- `now` is the panel host's current epoch seconds; `ts` is the epoch seconds of
  the newest completed resource sample, or `0` when the sampler has not
  produced one yet.
- `cpu` and `ram` are the latest whole-host percentages, or `null` when that
  reading is not available; `disks` maps only mount-point identifiers to the
  used-percentage readings.
- `policy` carries the user-configured threshold numbers: warning limits for
  CPU and RAM, the danger and critical cut points, and the disk threshold.
- `muted` reports the monitor's `/mute` window from `config.json`
  (`muted_until` later than now). CPU/RAM share one incident and danger or
  critical severities notify immediately, while normal warnings must persist
  for 120 seconds. Server mute suppresses all notifications from this phone
  feed, even critical incidents. The monitor's own Telegram delivery policy
  is unchanged.

In **More → Alerts**, an administrator can enable one paired server or send a
local test. Tap an incident to open Overview, not a server command. Disable or sign out to stop
background work.

Monitoring sessions can review server thresholds. With administration approval,
review and confirm one CPU, RAM (1–100%) or disk (10–99%) threshold change at a
time. The phone uses the existing server settings action and reads back policy;
an unconfirmed result is not proof of a change. Danger and critical cutoffs are
shown for reference.

**Delivery on this phone** is separate from server policy. An administrator
can select CPU, RAM and disk independently and configure quiet hours for the
selected profile. The start minute is included; the end minute is excluded.
An earlier end crosses midnight; equal endpoints are invalid. The saved named
time zone follows its daylight-saving transitions, not the phone's travel zone.
Critical bypass applies only to quiet hours. Manual phone mute (1, 8 or 24
hours) suppresses non-critical alerts; neither option can bypass server mute.
The feed contains resource and sampler incidents, not security events. None
of these phone settings mute Telegram or server security alerts.

Notification history shows the last 50 incident decisions, newest first.
Each row shows time, metric, severity or recovery, and delivery or suppression
outcome. It contains no session credentials or raw status documents. Switching
the monitored server or ending its session clears the incident book. Saved
phone rules survive process restart and subscription switches until sign-out.

Live checks use a user-started `dataSync` foreground service. After Android's
foreground time budget expires, WorkManager remains scheduled at a 15-minute
minimum interval. Doze, low battery or a missing private connection can delay
checks; incidents entirely between samples may be missed. Resume live checks
from Alerts. There are no repeat reminders for an unchanged incident.

A reachable panel reporting a sample older than two minutes raises a sampler
incident. No sample yet, an unreachable panel, invalid policy (HTTP 503), or an
older panel without this view does **not** prove the host is down. Failed checks
do not recover incidents or assume the server is unmuted. The phone does not
request administration access or guess thresholds from default settings.

## Permanent remote panel access

Open `/panelremote` from the Telegram menu to review restricted HTTPS access,
access from anywhere, connection status, or disabling remote access. Remote
settings are saved in `webconsole/webconsole_state.json`; the existing RDPSuite
scheduled task starts the panel with these settings after logon. An HTTPS
certificate, application IP policy, and matching firewall rule are maintained by
the existing remote-mode commands. A self-signed certificate requires browser
trust or replacement with a certificate trusted by the client.
