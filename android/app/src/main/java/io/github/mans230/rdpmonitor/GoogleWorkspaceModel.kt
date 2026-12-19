package io.github.mans230.rdpmonitor

import kotlinx.serialization.Serializable

@Serializable
internal enum class WorkspaceSection(val title: String) {
    READING("VM overview"), FAVORITES("Favorite shortcuts"), TOOLS("VM tools"),
    FLEET("Fleet tools"), INCIDENTS("Open incidents"), EVENTS("Recent events")
}

@Serializable
internal enum class WorkspaceTool(val action: String, val label: String, val keywords: String = "") {
    DASHBOARD("dashboard", "Dashboard", "overview resources network"),
    HEALTH("health", "Health", "incidents backups events timeline"),
    ALERTS("notifications", "Notifications", "alert history push"),
    WATCHDOG("watchdog", "Watchdog", "apps applications processes services recovery budgets"),
    HISTORY("history", "History", "readings sessions trends"),
    INVENTORY("inventory", "Inventory", "hardware windows updates software certificates expiry temperature"),
    SETTINGS("settings", "VM settings", "rules maintenance"),
    PLANNER("planner", "Planner", "compare cost renewal subscription storage assistant recovery checklist"),
    TEAM("team", "Team access", "shared VMs")
}

@Serializable
internal data class WorkspaceTarget(val tool: WorkspaceTool, val vm: String? = null) {
    fun available(health: GoogleHealth): Boolean {
        if (vm != null && vm !in health.machines) return false
        return when (tool) {
            WorkspaceTool.TEAM -> vm == null && health.teamsAvailable
            WorkspaceTool.PLANNER -> vm == null
            WorkspaceTool.HEALTH, WorkspaceTool.ALERTS -> true
            else -> vm != null
        }
    }

    fun description(health: GoogleHealth) =
        tool.label + " · " + (health.machines[vm]?.name ?: "Fleet")
}

internal fun GoogleHealth.workspaceTools(vm: String?) =
    WorkspaceTool.entries.map { WorkspaceTarget(it, vm) }.filter { it.available(this) }

internal const val workspaceNameLimit = 48
internal const val workspaceFavoriteLimit = 12

@Serializable
internal data class WorkspaceFavorite(val target: WorkspaceTarget, val name: String)

@Serializable
internal data class WorkspaceLayout(
    val order: List<WorkspaceSection> = WorkspaceSection.entries.toList(),
    val hidden: Set<WorkspaceSection> = emptySet(),
    val rows: Int = 3,
    val favorites: List<WorkspaceFavorite> = emptyList()
) {
    fun normalized(): WorkspaceLayout {
        val sections = WorkspaceSection.entries
        val valid = favorites.filter {
            it.name.isNotBlank() && it.name.length <= workspaceNameLimit &&
                it.name.none(Char::isISOControl) && (it.target.vm?.let(::validMachineId) != false)
        }.distinctBy { it.target }.take(workspaceFavoriteLimit)
        return copy(order = (order + sections).distinct(), hidden = hidden.takeIf { it.size < sections.size }.orEmpty(),
            rows = rows.coerceIn(1, 5), favorites = valid)
    }

    fun move(section: WorkspaceSection, delta: Int): WorkspaceLayout {
        val index = order.indexOf(section)
        if (index < 0 || index + delta !in order.indices) return this
        return copy(order = order.toMutableList().apply { add(index + delta, removeAt(index)) })
    }

    fun withFavorite(target: WorkspaceTarget, name: String?): WorkspaceLayout {
        val entries = favorites.toMutableList()
        val index = entries.indexOfFirst { it.target == target }
        if (name == null) entries.removeAll { it.target == target }
        else {
            val favorite = WorkspaceFavorite(target, name.trim())
            if (index < 0) entries.add(favorite) else entries[index] = favorite
        }
        return copy(favorites = entries).normalized()
    }
}

internal data class WorkspaceHit(val title: String, val detail: String, val target: WorkspaceTarget)

internal fun GoogleIncident.workspaceHit(machine: HealthVm): WorkspaceHit {
    val state = when {
        resolved != null -> "Resolved"
        acknowledged != null -> "Acknowledged"
        else -> "Open"
    }
    val severity = if (critical) "critical" else "warning"
    return WorkspaceHit(title, "$state $severity incident · ${machine.name}", WorkspaceTarget(WorkspaceTool.HEALTH, vm))
}

internal fun GoogleEvent.workspaceHit(machine: HealthVm) =
    WorkspaceHit(title, "Event · ${machine.name}", WorkspaceTarget(WorkspaceTool.HEALTH, vm))

// The search index lives only in memory. Every result is scoped to the current report.
internal fun GoogleHealth.workspaceSearch(query: String, favorites: List<WorkspaceFavorite>): List<WorkspaceHit> {
    val terms = query.trim().take(100).split(Regex("\\s+")).filter(String::isNotEmpty)
    if (terms.isEmpty()) return emptyList()
    fun matches(text: String) = terms.all { text.contains(it, ignoreCase = true) }
    val labels = machines.mapValues { (_, vm) ->
        (listOf(vm.name, vm.originalName, vm.group) + vm.tags).filter(String::isNotBlank).distinct().joinToString(" · ")
    }
    return buildList {
        favorites.filter { it.target.available(this@workspaceSearch) && matches(it.name) }.forEach {
            add(WorkspaceHit(it.name, it.target.description(this@workspaceSearch), it.target))
        }
        machines.values.forEach { vm ->
            val details = labels.getValue(vm.id)
            if (matches(details)) {
                add(WorkspaceHit(vm.name, details.removePrefix(vm.name).removePrefix(" · ").ifBlank { vm.contact.label },
                    WorkspaceTarget(WorkspaceTool.DASHBOARD, vm.id)))
            }
        }
        incidents.forEach { issue ->
            val machine = machines[issue.vm] ?: return@forEach
            val hit = issue.workspaceHit(machine)
            if (matches("${hit.title} ${hit.detail} ${issue.kind} ${labels[issue.vm]}")) add(hit)
        }
        events.forEach { event ->
            val machine = machines[event.vm] ?: return@forEach
            val hit = event.workspaceHit(machine)
            if (matches("${hit.title} ${hit.detail} ${event.kind} ${labels[event.vm]}")) add(hit)
        }
        fun tools(vm: String?) {
            workspaceTools(vm).forEach { target ->
                val tool = target.tool
                val keywords = "${tool.label} ${tool.action} ${tool.keywords}"
                val scope = labels[vm] ?: "Fleet"
                if (terms.any { keywords.contains(it, ignoreCase = true) } && matches("$keywords $scope")) {
                    add(WorkspaceHit(tool.label, "Tool · " + (machines[vm]?.name ?: "Fleet"), target))
                }
            }
        }
        tools(null)
        machines.keys.forEach(::tools)
    }
}

internal fun workspaceAge(report: Long, now: Long): String {
    if (report <= 0 || report > now + 5) return "Age unknown"
    val seconds = (now - report).coerceAtLeast(0)
    return when {
        seconds < 60 -> "$seconds s ago"
        seconds < 3600 -> "${seconds / 60} min ago"
        seconds < 86400 -> "${seconds / 3600} h ago"
        else -> "${seconds / 86400} d ago"
    }
}

internal fun workspaceLatency(latencyMs: Long?) =
    latencyMs?.takeIf { it >= 0 }?.let { "$it ms" } ?: "Latency unknown"

// Share only fixed labels, counts and durations. Never interpolate a report string or local configuration.
internal fun GoogleHealth.workspaceDiagnostics(latencyMs: Long?, now: Long): String = buildString {
    appendLine("RDPMonitor diagnostics")
    appendLine("Report · ${workspaceAge(this@workspaceDiagnostics.now, now)}")
    appendLine("Response · ${workspaceLatency(latencyMs)}")
    appendLine("VMs · ${machines.size}")
    Contact.entries.forEach { contact ->
        appendLine("${contact.label} · ${machines.values.count { it.contact == contact }}")
    }
    append("Open incidents · ${machines.values.sumOf { it.openCount.toLong() }}")
}
