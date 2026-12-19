package io.github.mans230.rdpmonitor

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import io.github.mans230.rdpmonitor.ui.components.Notice
import io.github.mans230.rdpmonitor.ui.components.PageTitle
import io.github.mans230.rdpmonitor.ui.components.Section
import io.github.mans230.rdpmonitor.ui.theme.Ground
import io.github.mans230.rdpmonitor.ui.theme.Muted
import io.github.mans230.rdpmonitor.ui.theme.Signal
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject

@Composable
internal fun GooglePlannerScreen(
    api: MonitorApi, token: String, health: GoogleHealth, expired: () -> Unit, back: () -> Unit
) {
    var session by remember(token) { mutableStateOf<Any?>(null) }
    LifecycleStartEffect(token) {
        session = Any()
        onStopOrDispose { session = null }
    }
    session?.let { active ->
        key(active) { GooglePlannerPage(health, { api.extension(token, "planner", it) }, expired, back) }
    }
}

private enum class PlannerPage { Costs, Compare, Recovery, Assistant }
private data class PlannerCall(val body: JsonObject? = null)

@Composable
internal fun GooglePlannerPage(
    health: GoogleHealth, request: suspend (JsonObject?) -> JsonObject, expired: () -> Unit, back: () -> Unit
) {
    var data by remember { mutableStateOf<PlannerReport?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf(PlannerDraft()) }
    var page by remember { mutableStateOf(PlannerPage.Costs) }
    var pending by remember { mutableStateOf<PlannerCall?>(PlannerCall()) }
    var discard by remember { mutableStateOf<(() -> Unit)?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var saved by remember { mutableStateOf(false) }
    val current = data?.machines?.find { it.vm == selected }
    val dirty = current != null && current.draft() != draft
    val sending = pending

    fun leave(action: () -> Unit) {
        if (dirty) discard = action else action()
    }

    BackHandler { if (sending == null) leave(back) }
    if (sending != null) {
        LaunchedEffect(sending) {
            failure = null
            saved = false
            try {
                val result = decodePlanner(request(sending.body))
                if (sending.body != null) {
                    val before = requireNotNull(current)
                    val after = result.machines.single { it.vm == before.vm }
                    require(after.version == before.version + 1 && after.draft().request(before) == sending.body)
                    saved = true
                }
                val next = result.machines.find { it.vm == selected } ?: result.machines.firstOrNull()
                selected = next?.vm
                draft = next?.draft() ?: PlannerDraft()
                data = result
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = when ((e as? Rejected)?.status) {
                    401, 403 -> { expired(); null }
                    404, 405 -> {
                        data = null
                        draft = PlannerDraft()
                        "Planner unavailable. Check VM ownership and relay support."
                    }
                    409 -> "Another device saved changes. Reload to review its version."
                    400 -> "Check the amounts, currency and renewal date."
                    else -> if (sending.body == null) "Could not reload plans. Any displayed plans may be out of date."
                        else "Save unconfirmed. Reload to check the saved plan."
                }
            } finally {
                pending = null
            }
        }
    }

    Surface(Modifier.fillMaxSize(), color = Ground) {
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 720.dp).fillMaxSize().imePadding().padding(horizontal = 16.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton({ leave(back) }, enabled = sending == null) { Text("Back") }
                    Spacer(Modifier.weight(1f))
                    TextButton({ leave { pending = PlannerCall() } }, enabled = sending == null) { Text("Reload plans") }
                    if (current != null) {
                        Button({ pending = PlannerCall(draft.request(current)) },
                            enabled = sending == null && dirty && draft.problem() == null) { Text("Save") }
                    }
                }
                if (sending != null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(if (sending.body == null) "Loading plans…" else "Saving plan…")
                    return@Column
                }
                val report = data
                val update: (PlannerDraft) -> Unit = {
                    draft = it
                    saved = false
                }
                key(page, selected) {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).testTag("planner")
                        .padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        failure?.let { Notice(it, warning = true) }
                        if (report != null && current == null) Text("No owned VMs are linked.")
                        if (report != null && current != null) {
                            PageTitle("VM planner", "Health snapshot · ${plannerTime(health.now)}")
                            if (saved) Text("Plan saved.", color = Signal)
                            if (dirty) Text("Unsaved changes to ${health.label(current.vm)}")
                            draft.problem()?.let { Notice(it, warning = true) }
                            PlannerPicker("VM", current, report.machines, health) { next ->
                                if (next != current) leave {
                                    selected = next.vm
                                    draft = next.draft()
                                    failure = null
                                    saved = false
                                }
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                PlannerPage.entries.forEach { option ->
                                    FilterChip(page == option, { page = option }, label = { Text(option.name) })
                                }
                            }
                            val machine = health.machines[current.vm]
                            when (page) {
                                PlannerPage.Costs -> PlannerCosts(report, health, draft, update)
                                PlannerPage.Compare -> PlannerCompare(report, health, current)
                                PlannerPage.Recovery -> PlannerRecovery(current, machine, draft, update)
                                PlannerPage.Assistant -> AskPlanner(health, current.vm)
                            }
                        }
                    }
                }
            }
        }
    }
    discard?.let { action ->
        AlertDialog(onDismissRequest = { discard = null }, title = { Text("Discard unsaved changes?") },
            confirmButton = { TextButton({ discard = null; action() }) { Text("Discard") } },
            dismissButton = { TextButton({ discard = null }) { Text("Keep editing") } })
    }
}

private fun GoogleHealth.label(id: String) = machines[id]?.let { "${it.name} · ${id.take(8)}" } ?: id

@Composable
private fun PlannerPicker(
    title: String, current: PlannerVm, choices: List<PlannerVm>, health: GoogleHealth, select: (PlannerVm) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton({ expanded = true }, enabled = choices.size > 1) {
            Text("$title · ${health.label(current.vm)}")
        }
        DropdownMenu(expanded, { expanded = false }) {
            choices.forEach { choice ->
                DropdownMenuItem(text = { Text(health.label(choice.vm)) }, onClick = {
                    expanded = false
                    select(choice)
                })
            }
        }
    }
}

@Composable
private fun PlannerCosts(report: PlannerReport, health: GoogleHealth, draft: PlannerDraft, update: (PlannerDraft) -> Unit) {
    Section("Monthly estimate", "Enter monthly equivalents. Leave missing amounts blank or enter 0 for free.") {
        OutlinedTextField(draft.currency, { if (it.length <= 3) update(draft.copy(currency = it.uppercase(Locale.ROOT))) },
            Modifier.fillMaxWidth(), singleLine = true, label = { Text("Currency code") })
        val options = KeyboardOptions(keyboardType = KeyboardType.Decimal)
        OutlinedTextField(draft.subscription, { if (it.length <= 12) update(draft.copy(subscription = it)) },
            Modifier.fillMaxWidth(), singleLine = true, keyboardOptions = options, label = { Text("Subscription") })
        OutlinedTextField(draft.storage, { if (it.length <= 12) update(draft.copy(storage = it)) },
            Modifier.fillMaxWidth(), singleLine = true, keyboardOptions = options, label = { Text("Storage cost") })
        OutlinedTextField(draft.renewal, { if (it.length <= 10) update(draft.copy(renewal = it)) },
            Modifier.fillMaxWidth(), singleLine = true, label = { Text("Renewal date (YYYY-MM-DD)") })
    }
    Section("Saved fleet costs", "Monthly totals include entered amounts only. Currencies stay separate.") {
        if (report.totals.isEmpty()) Text("No saved amounts.")
        report.totals.toSortedMap().forEach { (currency, group) ->
            Text("$currency ${plannerMoney(group.total)}", style = MaterialTheme.typography.titleMedium)
            Text("Subscriptions ${plannerMoney(group.subscription)} · Storage ${plannerMoney(group.storage)}")
        }
        val incomplete = report.machines.count { it.subscription == null || it.storage == null }
        if (incomplete > 0) Text("VMs with missing amounts · $incomplete", color = Muted)
    }
    Section("Saved renewals", "Dates as of ${plannerTime(report.now)}. Update each date after renewal.") {
        val renewals = report.machines.filter { it.renewal != null }.sortedBy { it.renewal }
        if (renewals.isEmpty()) Text("No renewal dates saved.")
        renewals.forEach {
            Text(health.label(it.vm), style = MaterialTheme.typography.titleSmall)
            Text(it.renewalLabel(report.now))
        }
    }
}

@Composable
private fun PlannerCompare(report: PlannerReport, health: GoogleHealth, left: PlannerVm) {
    val choices = report.machines.filter { it.vm != left.vm }
    if (choices.isEmpty()) {
        Notice("Link a second VM to compare servers.")
        return
    }
    var other by remember { mutableStateOf(choices.first().vm) }
    val right = choices.firstOrNull { it.vm == other } ?: choices.first()
    PlannerPicker("Compare with", right, choices, health) { other = it.vm }
    val a = health.machines[left.vm]
    val b = health.machines[right.vm]
    Section("Side by side", "Health uses the snapshot above. Costs and checks use saved plans.") {
        CompareValues("VM", health.label(left.vm), health.label(right.vm))
        CompareValues("Reporting", a?.contact?.label, b?.contact?.label)
        CompareValues("Last seen", plannerTime(a?.lastSeen), plannerTime(b?.lastSeen))
        CompareValues("Open incidents", a?.openCount?.toString(), b?.openCount?.toString())
        CompareValues("CPU", a?.reading(a.cpu), b?.reading(b.cpu))
        CompareValues("RAM", a?.reading(a.ram), b?.reading(b.ram))
        CompareValues("Fullest disk", a?.reading(a.disk), b?.reading(b.disk))
        CompareValues("Last successful backup", plannerTime(a?.backup?.success), plannerTime(b?.backup?.success))
        CompareValues("Restore drill", a?.backup?.restoreLabel(), b?.backup?.restoreLabel())
        CompareValues("Manual checks", "${left.steps.size}/${plannerSteps.size}", "${right.steps.size}/${plannerSteps.size}")
        CompareValues("Subscription per month", left.price(left.subscription), right.price(right.subscription))
        CompareValues("Storage per month", left.price(left.storage), right.price(right.storage))
        CompareValues("Renewal", left.renewalLabel(report.now), right.renewalLabel(report.now))
    }
}

@Composable
private fun CompareValues(label: String, left: String?, right: String?) {
    Text(label, color = Muted, style = MaterialTheme.typography.labelLarge)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(left ?: "Unknown", Modifier.weight(1f))
        Text(right ?: "Unknown", Modifier.weight(1f))
    }
    HorizontalDivider()
}

@Composable
private fun PlannerRecovery(
    current: PlannerVm, machine: HealthVm?, draft: PlannerDraft, update: (PlannerDraft) -> Unit
) {
    Section("Recovery evidence", "Last seen · ${plannerTime(machine?.lastSeen)}") {
        Text(machine?.backup?.summary() ?: "Backup and restore evidence unavailable.")
    }
    Section("Manual checklist", "Save to record checks. These are your confirmations. No recovery action runs.") {
        Text("${draft.steps.size} of ${plannerSteps.size} checked")
        plannerSteps.forEach { (id, label) ->
            val checked = id in draft.steps
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox) {
                update(draft.copy(steps = if (it) draft.steps + id else draft.steps - id))
            }, verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked, null)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(label)
                    if (checked) Text(current.steps[id]?.let(::plannerTime) ?: "Awaiting save",
                        color = Muted, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun AskPlanner(health: GoogleHealth, vm: String) {
    var question by remember { mutableStateOf("") }
    var answer by remember { mutableStateOf<String?>(null) }
    Section("Incident assistant", "The app classifies English questions on this device. It uses the selected VM’s snapshot only.") {
        Text("Try “What changed?” or “When was the last backup?” It cannot establish causes or run actions. Keep secrets out.")
        OutlinedTextField(question, {
            if (it.length <= 160) {
                question = it
                answer = null
            }
        }, Modifier.fillMaxWidth().testTag("planner-question"), singleLine = true,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
            label = { Text("Ask about this VM") })
        Button({ answer = PlannerAssistant.answer(health, vm, question) }, enabled = question.isNotBlank()) {
            Text("Ask on device")
        }
        answer?.let { Text(it, Modifier.testTag("planner-answer")) }
    }
}
