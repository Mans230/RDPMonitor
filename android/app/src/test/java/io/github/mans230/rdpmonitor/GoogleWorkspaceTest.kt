package io.github.mans230.rdpmonitor

import org.junit.Assert.*
import org.junit.Test

class GoogleWorkspaceTest {
    private val sample = decodeGoogleHealth(healthFixture())
    private val vm = sample.machines.getValue(remoteVm).copy(
        name = "Night lab", group = "West", tags = listOf("Compiler", "QA")
    )
    private val report = sample.copy(machines = sample.machines + (remoteVm to vm))

    @Test fun searchesAliasesOriginalNamesTagsGroupsAndEveryRecord() {
        for (term in listOf("BUILD", "nIGht", "west", "Compiler", " QA  lab ")) {
            assertEquals(WorkspaceTarget(WorkspaceTool.DASHBOARD, remoteVm),
                report.workspaceSearch(term, emptyList()).first().target)
        }
        fun search(text: String) = report.workspaceSearch(text, emptyList()).map { it.title }
        assertEquals(listOf("Publisher late"), search("resolved critical"))
        assertEquals(listOf("First contact"), search("compiler connected"))
        assertEquals(listOf("Disk full"), search("disk full"))
        assertEquals(listOf("Disk alert"), search("office opened"))
        assertTrue(search("  ").isEmpty())
        val shortcut = WorkspaceFavorite(WorkspaceTarget(WorkspaceTool.INVENTORY, remoteVm), "Weekly review")
        assertEquals(shortcut.target, report.workspaceSearch("weekly", listOf(shortcut)).single().target)
    }

    @Test fun revokedVmCannotBeFoundViaStaleEventsIncidentsOrSavedShortcuts() {
        val revoked = report.copy(machines = report.machines - remoteVm)
        val old = WorkspaceFavorite(WorkspaceTarget(WorkspaceTool.WATCHDOG, remoteVm), "Secret")
        listOf("secret", "late", "first", "compiler", "build").forEach {
            assertTrue(revoked.workspaceSearch(it, listOf(old)).isEmpty())
        }
        assertFalse(old.target.available(revoked))
        assertTrue(revoked.workspaceTools(remoteVm).isEmpty())
        assertEquals(WorkspaceTarget(WorkspaceTool.WATCHDOG, "local"),
            revoked.workspaceSearch("watchdog", emptyList()).single().target)
    }

    @Test fun toolAvailabilityFollowsServerCapabilitiesAndVmScope() {
        assertEquals(setOf("health", "notifications", "planner"),
            report.workspaceTools(null).map { it.tool.action }.toSet())
        assertEquals(setOf("health", "notifications", "dashboard", "watchdog", "history", "inventory", "settings"),
            report.workspaceTools(remoteVm).map { it.tool.action }.toSet())
        assertEquals(WorkspaceTarget(WorkspaceTool.INVENTORY, remoteVm),
            report.workspaceSearch("QA inventory", emptyList()).single().target)
        assertTrue(report.workspaceSearch("team access", emptyList()).isEmpty())
        val empty = report.copy(machines = emptyMap(), teamsAvailable = true)
        assertEquals(WorkspaceTarget(WorkspaceTool.TEAM), empty.workspaceSearch("team", emptyList()).single().target)
        assertTrue(empty.workspaceSearch("dashboard", emptyList()).isEmpty())
        assertFalse(WorkspaceTarget(WorkspaceTool.TEAM, remoteVm).available(report.copy(teamsAvailable = true)))
    }

    @Test fun findsCertificateAndRecoveryToolsByFeature() {
        fun find(text: String) = report.workspaceSearch(text, emptyList()).single().target
        assertEquals(WorkspaceTarget(WorkspaceTool.INVENTORY, remoteVm), find("QA certificate"))
        assertEquals(WorkspaceTarget(WorkspaceTool.WATCHDOG, remoteVm), find("QA budget"))
        assertEquals(WorkspaceTarget(WorkspaceTool.PLANNER), find("recovery checklist"))
        assertEquals(WorkspaceTarget(WorkspaceTool.PLANNER), find("assistant"))
    }

    @Test fun layoutAndShortcutsAreBoundedAndEditable() {
        val defaults = WorkspaceLayout()
        val reordered = defaults.move(WorkspaceSection.FAVORITES, -1)
        assertEquals(WorkspaceSection.FAVORITES, reordered.order.first())
        assertEquals(reordered, reordered.move(WorkspaceSection.FAVORITES, -1))
        val bad = reordered.copy(order = listOf(WorkspaceSection.EVENTS, WorkspaceSection.EVENTS),
            rows = 5000, hidden = WorkspaceSection.entries.toSet()).normalized()
        assertTrue(bad.hidden.isEmpty())
        assertEquals(5, bad.rows)
        assertEquals(WorkspaceSection.entries.size, bad.order.size)
        assertEquals(WorkspaceSection.EVENTS, bad.order.first())
        val target = WorkspaceTarget(WorkspaceTool.DASHBOARD, remoteVm)
        val first = reordered.withFavorite(target, " New ").withFavorite(target, "Renamed")
        assertEquals("Renamed", first.favorites.single().name)
        assertEquals(reordered, first.withFavorite(target, null))
        assertEquals(reordered, reordered.withFavorite(target, "x".repeat(workspaceNameLimit + 1)))
        assertEquals(reordered, reordered.withFavorite(target, " "))
        val many = (1..20).map {
            WorkspaceFavorite(target.copy(vm = it.toString().padStart(32, '0')), "Shortcut $it")
        }
        assertEquals(workspaceFavoriteLimit, defaults.copy(favorites = many).normalized().favorites.size)
    }

    @Test fun diagnosticsUseOnlyCountsAndDurationsEvenWhenEveryReportStringIsPrivate() {
        val secret = "PRIVATE-tag-user-path"
        val hostile = report.copy(
            machines = report.machines.mapValues { (_, machine) ->
                machine.copy(name = secret, originalName = secret, group = secret, tags = listOf(secret))
            },
            incidents = report.incidents.map { it.copy(title = secret, kind = secret, delivery = secret) },
            events = report.events.map { it.copy(title = secret, kind = secret) }
        )
        val preview = hostile.workspaceDiagnostics(0L, report.now + 65)
        assertEquals(report.workspaceDiagnostics(0L, report.now + 65), preview)
        assertTrue(preview.contains("1 min ago"))
        assertTrue(preview.contains("0 ms"))
        assertTrue(preview.contains("Open incidents · 1"))
        for (value in listOf(secret, remoteVm, "Night lab", "Office", "1700000000", "Disk full", "First contact"))
            assertFalse(preview.contains(value))
        assertEquals("Age unknown", workspaceAge(report.now, report.now - 90))
        assertEquals("Latency unknown", workspaceLatency(null))
        assertEquals("Latency unknown", workspaceLatency(-1))
    }
}
