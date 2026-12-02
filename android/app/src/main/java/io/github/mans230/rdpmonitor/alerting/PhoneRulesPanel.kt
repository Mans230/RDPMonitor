package io.github.mans230.rdpmonitor.alerting

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import io.github.mans230.rdpmonitor.core.model.ServerProfile
import io.github.mans230.rdpmonitor.ui.components.*
import java.time.ZoneId

private fun PhoneRules.categories() = listOfNotNull("CPU".takeIf { cpu }, "RAM".takeIf { ram }, "Disk".takeIf { disk })
    .joinToString().ifEmpty { "None" }

@Composable private fun RuleSummary(rules: PhoneRules) {
    Text("Notify for: ${rules.categories()}")
    Text(if (rules.quiet) "Quiet hours: ${clockLabel(rules.startMinute)}–${clockLabel(rules.endMinute)} (${rules.zone})" else "Quiet hours: off")
    Text("Critical alerts during quiet hours: ${if (rules.criticalBypass) "allowed" else "silenced"}")
}

@Composable private fun RuleToggle(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox, onValueChange = change), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onCheckedChange = null)
        Text(label)
    }
}

@Composable internal fun PhoneRulesPanel(profile: ServerProfile, rules: PhoneRules, editable: Boolean,
                                        save: (PhoneRules, PhoneRules) -> String?) {
    var editing by remember(rules, editable) { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }
    CossPanel {
        Text("Delivery on this phone")
        RuleSummary(rules)
        Text("These rules never change Telegram or server security alerts. Server mute takes precedence.")
        if (editable) CossOutlinedButton(onClick = { feedback = null; editing = true }) { Text("Edit phone rules") }
        else Text("Read-only · Connect with administration approval to edit rules.")
        feedback?.let { Text(it) }
    }
    if (!editing) return
    var draft by remember { mutableStateOf(rules) }
    var start by remember { mutableStateOf(clockLabel(rules.startMinute)) }
    var end by remember { mutableStateOf(clockLabel(rules.endMinute)) }
    var zone by remember { mutableStateOf(rules.zone) }
    var review by remember { mutableStateOf<PhoneRules?>(null) }
    val from = clockMinute(start)
    val until = clockMinute(end)
    val zoneValid = remember(zone) { runCatching { ZoneId.of(zone) }.isSuccess }
    val valid = !draft.quiet || (from != null && until != null && from != until && zoneValid)
    val candidate = review
    CossDialog(onDismissRequest = { editing = false }, title = { Text(if (candidate == null) "Edit phone rules" else "Confirm phone rules") },
        description = "${profile.name} · ${profile.origin}", text = {
            if (candidate != null) RuleSummary(candidate)
            else Column {
                RuleToggle("CPU alerts", draft.cpu) { draft = draft.copy(cpu = it) }
                RuleToggle("RAM alerts", draft.ram) { draft = draft.copy(ram = it) }
                RuleToggle("Disk alerts", draft.disk) { draft = draft.copy(disk = it) }
                RuleToggle("Use quiet hours", draft.quiet) { draft = draft.copy(quiet = it) }
                if (draft.quiet) {
                    CossField("Start (HH:mm)", start, { start = it })
                    CossField("End (HH:mm)", end, { end = it })
                    CossField("Time zone", zone, { zone = it }, hint = "Named zone, e.g. Europe/London. Includes daylight-saving changes.")
                    CossTextButton(onClick = { zone = ZoneId.systemDefault().id }) { Text("Use current phone zone") }
                    Text("Start is included; end is excluded. An earlier end is the following day.")
                    if (!valid) Text("Enter two distinct 24-hour times and a valid time zone.")
                }
                RuleToggle("Allow critical alerts during quiet hours", draft.criticalBypass) { draft = draft.copy(criticalBypass = it) }
            }
        }, confirmButton = {
            CossButton(enabled = valid, onClick = {
                if (candidate == null) review = if (draft.quiet) draft.copy(startMinute = from!!, endMinute = until!!, zone = zone) else draft
                else { feedback = save(rules, candidate) ?: "Phone rules saved."; editing = false }
            }) { Text(if (candidate == null) "Review changes" else "Save phone rules") }
        }, dismissButton = { CossTextButton(onClick = { editing = false }) { Text("Cancel") } })
}
