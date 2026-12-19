package io.github.mans230.rdpmonitor

import java.time.LocalDate
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

internal val plannerSteps = linkedMapOf(
    "contacts" to "Confirm recovery contacts and escalation order",
    "access" to "Check emergency access with the responsible person",
    "copy" to "Locate a separate backup and confirm its retention",
    "target" to "Identify an isolated restore environment",
    "verify" to "Review a test restore and verify application data",
    "handover" to "Record recovery time and get owner sign-off"
)

private const val day = 86400L
private const val maxTime = 253402300799L
private const val maxAmount = 99_999_999_999L
private val currencyCode = Regex("[A-Z]{3}")
private val amount = Regex("[0-9]{1,9}([.,][0-9]{1,2})?")
private val isoDate = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
private val utc = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm 'UTC'", Locale.ROOT).withZone(ZoneOffset.UTC)

internal fun plannerTime(value: Long?) = value?.let { utc.format(Instant.ofEpochSecond(it)) } ?: "Unknown"
internal fun plannerMoney(value: Long) = "${value / 100}.${(value % 100).toString().padStart(2, '0')}"

private fun hundredths(raw: String): Long? {
    if (!amount.matches(raw)) return null
    val normalized = raw.replace(',', '.')
    return normalized.substringBefore('.').toLong() * 100 +
        normalized.substringAfter('.', "").padEnd(2, '0').toLong()
}

private fun renewalSeconds(raw: String): Long? {
    if (!isoDate.matches(raw)) return null
    return runCatching { LocalDate.parse(raw).toEpochDay() * day }.getOrNull()?.takeIf { it in 0..maxTime }
}

@Serializable
internal data class PlannerTotal(val subscription: Long, val storage: Long, val total: Long)

@Serializable
internal data class PlannerVm(
    val vm: String, val version: Long, val currency: String,
    val subscription: Long?, val storage: Long?, val renewal: Long?, val steps: Map<String, Long>
) {
    fun draft() = PlannerDraft(
        currency, subscription?.let(::plannerMoney).orEmpty(), storage?.let(::plannerMoney).orEmpty(),
        renewal?.let { LocalDate.ofEpochDay(it / day).toString() }.orEmpty(), steps.keys
    )

    fun renewalLabel(now: Long): String {
        val date = renewal ?: return "Unscheduled"
        val days = date / day - now / day
        val status = when {
            days < 0 -> "${-days} d overdue"
            days == 0L -> "today"
            days == 1L -> "tomorrow"
            else -> "in $days d"
        }
        return "${LocalDate.ofEpochDay(date / day)} · $status"
    }

    fun price(value: Long?) = value?.let { "$currency ${plannerMoney(it)}" } ?: "Unknown"
}

@Serializable
internal data class PlannerReport(
    val now: Long, val machines: List<PlannerVm>, val totals: Map<String, PlannerTotal>
)

internal fun decodePlanner(body: JsonObject): PlannerReport {
    val data = Json.decodeFromJsonElement<PlannerReport>(body)
    require(data.now in 1..maxTime && data.machines.size <= 33)
    require(data.machines.distinctBy { it.vm }.size == data.machines.size)
    data.machines.forEach { row ->
        require(validMachineId(row.vm) && row.version in 0 until Long.MAX_VALUE)
        require(row.currency.isEmpty() || currencyCode.matches(row.currency))
        listOfNotNull(row.subscription, row.storage).forEach {
            require(it in 0..maxAmount && row.currency.isNotEmpty())
        }
        require(row.renewal == null || row.renewal in 0..maxTime && row.renewal % day == 0L)
        require(row.steps.all { (key, time) -> key in plannerSteps && time in 1..maxTime })
    }
    val expected = data.machines.filter { it.subscription != null || it.storage != null }
        .groupBy { it.currency }.mapValues { (_, rows) ->
            val sub = rows.sumOf { it.subscription ?: 0L }
            val storage = rows.sumOf { it.storage ?: 0L }
            PlannerTotal(sub, storage, sub + storage)
        }
    require(expected == data.totals)
    return data
}

internal data class PlannerDraft(
    val currency: String = "", val subscription: String = "", val storage: String = "",
    val renewal: String = "", val steps: Set<String> = emptySet()
) {
    fun problem(): String? = when {
        (currency.isNotEmpty() || subscription.isNotEmpty() || storage.isNotEmpty()) &&
            !currencyCode.matches(currency) -> "Enter a three-letter currency such as EUR."
        listOf(subscription, storage).any { it.isNotEmpty() && hundredths(it) == null } ->
            "Use up to nine digits and two decimal places. Leave unknown amounts blank."
        renewal.isNotEmpty() && renewalSeconds(renewal) == null ->
            "Use a valid YYYY-MM-DD date from 1970 onward."
        !plannerSteps.keys.containsAll(steps) -> "Unknown recovery step."
        else -> null
    }

    fun request(current: PlannerVm): JsonObject = buildJsonObject {
        require(problem() == null && validMachineId(current.vm))
        put("vm", current.vm)
        put("base", current.version)
        put("currency", currency)
        put("subscription", JsonPrimitive(hundredths(subscription)))
        put("storage", JsonPrimitive(hundredths(storage)))
        put("renewal", JsonPrimitive(renewalSeconds(renewal)))
        putJsonArray("steps") { steps.sorted().forEach { add(it) } }
    }
}

internal fun HealthVm.reading(value: Double?): String =
    value?.takeIf { contact == Contact.ONLINE && it in 0.0..100.0 }
        ?.let { String.format(Locale.ROOT, "%.1f%%", it) } ?: "Unknown"

internal fun BackupEvidence.restoreLabel() = when {
    drill == null || drillOk == null -> "Unknown"
    drillOk -> "Passed · ${plannerTime(drill)}"
    else -> "Failed · ${plannerTime(drill)}"
}

internal fun BackupEvidence.summary(): String = buildString {
    appendLine("Last successful backup · ${plannerTime(success)}")
    appendLine("Last reported failure · ${plannerTime(failure)}")
    appendLine("Restore drill · ${restoreLabel()}")
    if (failure != null && (success == null || failure >= success)) {
        appendLine("No later backup success is recorded.")
    }
    if (success != null && drill != null && drill < success) {
        appendLine("The drill predates the latest recorded backup.")
    }
    append("These reports cannot confirm that a particular copy is recoverable.")
}
