package io.github.mans230.rdpmonitor

import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

internal val policyMetrics = mapOf("cpu" to "CPU", "ram" to "RAM", "disk" to "Fullest disk")

@Serializable
internal data class PolicyRule(
    val enabled: Boolean, val severity: String, val threshold: Int, val recovery: Int,
    val duration: Int, @SerialName("recovery_duration") val recoveryDuration: Int
) {
    init {
        require(severity in listOf("warning", "critical"))
        require(threshold in 1..100 && recovery in 0 until threshold)
        require(duration in 0..86400 && recoveryDuration in 0..86400)
    }

    fun preview(percent: Int, seconds: Int): String = when {
        !enabled -> "Disabled. No custom alert."
        percent >= threshold && seconds >= duration -> "Opens a $severity incident."
        percent >= threshold -> "Opens after another ${duration - seconds} s."
        percent <= recovery && seconds >= recoveryDuration -> "Resolves an open incident."
        percent <= recovery -> "Resolves after another ${recoveryDuration - seconds} s."
        else -> "No change. An open incident stays open."
    }

    fun summary(): String {
        val state = if (enabled) severity else "disabled, $severity"
        return "$state · ≥$threshold% for ${duration}s · recover at ≤$recovery% for ${recoveryDuration}s"
    }
}

@Serializable
internal data class PolicyWindow(val start: Long, val end: Long) {
    init { require(start in 1..253402300799L && end in (start + 1)..(start + 604800)) }
    fun overlaps(other: PolicyWindow) = start < other.end && other.start < end
}

internal val policyDateFormat: DateTimeFormatter =
    DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withResolverStyle(ResolverStyle.STRICT)

// Reject nonexistent and ambiguous wall times instead of silently shifting a window.
internal fun policyStart(input: String, zone: ZoneId): Long? = runCatching {
    val date = LocalDateTime.parse(input.trim(), policyDateFormat)
    date.toEpochSecond(zone.rules.getValidOffsets(date).single())
}.getOrNull()

@Serializable
internal data class VmPolicy(
    val alias: String, val group: String, val favorite: Boolean, val notifications: Boolean,
    val tags: List<String>, val windows: List<PolicyWindow>, val rules: Map<String, PolicyRule>
) {
    fun problem(): String? = when {
        alias.codePointCount(0, alias.length) > 64 -> "Use up to 64 characters for the alias."
        group.codePointCount(0, group.length) > 32 -> "Use up to 32 characters for the group."
        tags.size > 8 || tags.any { it.isBlank() || it.codePointCount(0, it.length) > 24 || ',' in it } ->
            "Use up to eight tags of 24 characters each."
        tags.distinctBy { it.lowercase() }.size != tags.size -> "Remove duplicate tags."
        windows.size > 8 || windows.zipWithNext().any { (a, b) -> a.end > b.start } ->
            "Use up to eight separate maintenance windows."
        rules.keys.any { it !in policyMetrics } -> "Unknown monitoring rule."
        else -> null
    }
}

@Serializable
internal data class PolicyVersion(
    val version: Long, val at: Long?, @SerialName("restored_from") val restoredFrom: Long?,
    val policy: VmPolicy
)

@Serializable
internal data class PolicyReport(val vm: String, val name: String, val now: Long, val versions: List<PolicyVersion>)

internal fun decodePolicy(vm: String, body: JsonObject): PolicyReport {
    val data = Json.decodeFromJsonElement<PolicyReport>(body)
    require(validMachineId(vm) && data.vm == vm && data.now in 1..253402300799L)
    require(data.versions.size in 1..20 && data.versions.zipWithNext().all { (a, b) -> a.version > b.version })
    data.versions.forEach {
        require(it.version >= 0 && it.policy.problem() == null)
        require(if (it.version == 0L) it.at == null else it.at != null && it.at in 1..253402300799L)
        require(it.restoredFrom == null || it.restoredFrom in 0 until it.version)
    }
    return data
}

internal fun policyRequest(vm: String, base: Long? = null, save: VmPolicy? = null, restore: Long? = null) =
    buildJsonObject {
        require(validMachineId(vm))
        require(save == null || restore == null)
        require((base == null) == (save == null && restore == null))
        put("vm", vm)
        if (base != null) put("base", base)
        when {
            save != null -> {
                require(save.problem() == null)
                put("op", "save")
                put("policy", Json.encodeToJsonElement(save))
            }
            restore != null -> {
                put("op", "restore")
                put("version", restore)
            }
            else -> put("op", "read")
        }
    }
