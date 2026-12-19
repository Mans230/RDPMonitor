# Sharing one VM

Team access requires the JSON boolean `shared_accounts: true`. This setting
allows other Google accounts to sign in and use their **own** account features.
To restrict secondary sign-ins, set `team_subjects` to an array of permitted
Google subject strings. Check the existing account policy before enabling it.
A team grant never delegates ownership, provisioning or credentials.

## Phone flow

1. The teammate signs in to the same relay, opens **Team access → Shared with
   me** and taps **Get join code**. Send the code privately to the VM owner.
2. In **Manage access**, the owner chooses one VM and a role, enters that code
   and taps **Review access**. A viewer can see the machine label, status,
   contact time, aggregate resource use and recent incidents. A responder can
   also acknowledge open incidents. Both see incident titles, which may
   describe a threshold that was crossed.
3. Compare the eight-character reference on both screens over a trusted
   channel. Check the VM and role. Only then tap **Grant access**. Keep the
   reference to identify this particular grant later. The reference alone
   cannot authorize access. No email or raw account ID is displayed.
4. To remove access, select the matching VM and reference under **Manage
   access**, then confirm **Revoke access**. To change roles, revoke the
   existing grant and repeat the flow with a fresh code.

One code or review may be outstanding per requesting subject. A new code
invalidates both. The five-minute lifetime covers review and confirmation
together. A successful review consumes the original code. Cancelling review
leaves access unchanged and requires a new code. The code has 80 random bits
and only its SHA-256 digest is stored. Session expiry or sign-out blocks further
requests from that session. Confirmed grants are bound to Google subjects and
persist across sign-ins and relay restarts until revoked or unlinked.

## Integration

Install `fleet_team.install(app, config, database, account, clock)` after the
machine and incident tables exist. The Flask endpoint name is `team`. Use the
existing private proxy guard, 16 KiB request limit, no-store response policy and
bearer session validation. Call `fleet_team.forget(conn, owner, vm)` in the
unlink transaction. The Android entry point is
`GoogleTeamScreen(api, token, expired, back)`. It calls
`api.extension(token, "team", body)`. Omit the body for reads.

`GET /google/team` returns `enabled`, `now`, `live`, `owned` (VM id and label as
name), `given` (grant id, vm, role, reference), `machines` (received VMs with
grant, role and reference), `incidents` and an empty `events` array. The last
three arrays reuse the health decoder. Only the VM owner sees their outgoing
grant directory. Each VM contributes up to 12 recent incidents, open first.
The open count includes all open incidents. Each subject can issue 32 grants
and receive 16. A stale evaluation clock sets `live` false and omits shared
readings and incidents while keeping owner controls available.

Send JSON to `POST /google/team` with the following exact fields. All times
are Unix seconds.

| action | Other fields | Response |
| --- | --- | --- |
| code | none | code, reference, expires |
| review | code, vm, role (`viewer` or `responder`) | review, reference, vm, role, expires |
| confirm | review | ok |
| revoke | grant | ok |
| ack | grant, incident (positive integer) | ok |

Only the server resolves the acting subject and the other party. The random
review handle binds the owner, member, VM and role in SQLite. Writes serialize
with revocation and unlink. Each acknowledgement checks the current responder
grant and the open incident's owner and VM in that transaction. Duplicate
acknowledgements on an open issue are idempotent. Owners see a timeline entry
with the reference. The private `team_audit` table retains the newest 200
grant, revoke and acknowledgement changes per owner, including subject, role,
VM, timestamp and incident when applicable. Unlink removes reviews, grants
and audit for the VM. Local owner rotation clears old local records.

Revocation blocks subsequent server access immediately. Already delivered
data cannot be recalled. The screen refreshes every 15 seconds while active
and clears shared data on read failure. No automatic retries of writes.
Session rejection (401 or 403) exits to sign-in. Missing or unauthorized
records return 404, duplicate grants 409, invalid or consumed codes and
reviews 410, capacity limits 429 and malformed action fields 400.

When sharing is disabled, an authorized GET returns only `enabled: false`
and writes return 404. Restarting disabled clears pending reviews and codes.
Existing grants remain dormant and become usable again if re-enabled.
Revoke them first for permanent removal. Removing an account from the
allowlist also blocks access to records shared by that account.
