# Recovery history

The [local watchdog settings](APP-WATCH.md#optional-local-recovery) describe
the opt-in policy and initial state file. Monitoring works with recovery
disabled. Neither client can enable recovery or submit a command.

The collector checks the latest local observation, current watch list and
policy before recording an attempt. A sample older than 60 seconds is
ineligible. It locks the state file and writes a reservation before asking
Windows to act. A missing, locked or invalid ledger prevents an attempt.
Never replace the ledger during repair or clear it to bypass the cooldown.

| Recorded result | Meaning |
|---|---|
| Reserved | The attempt consumed a slot. Its outcome is unknown. |
| Requested | Windows accepted a service start request. Check a fresh reading for running status. |
| Skipped | A local condition changed or the service was ineligible. |
| Failed | The service could not be checked or started. |
| Manual | Windows logged an application event for the desktop operator. The app still needs manual attention. |
| Notice failed | Windows could not record the manual notice. |

Review **Workspace → Watchdog** or **Advanced → Watchdog**. Up to eight
recent outcomes are retained locally and filtered to selected targets.
The history can arrive after the observation that triggered it. It remains
historical when VM contact or the 90-second watchdog reading expires.
Sampling can miss short interruptions.

To disable future attempts, turn off the local policy and remove the
recovery opt-in from the collector environment. Keep the ledger intact.
This does not reverse a request already accepted by Windows.
