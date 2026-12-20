package io.github.mans230.rdpmonitor

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import io.github.mans230.rdpmonitor.feature.activity.RecentActivity
import io.github.mans230.rdpmonitor.core.model.Incident
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
import java.io.File
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GoogleMonitorTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private fun direct(width: Int) {
        val sample = org.json.JSONObject("""{"ts":1700000000,"cpu":14.1,"ram":42.0,"disks":{"C":60.0},"uptime":22222}""")
        var target = ""
        ui.setContent { RdpTheme {
            io.github.mans230.rdpmonitor.ui.DirectOverview(sample, "Connected", { target = "refresh" },
                { target = "linked" }, { target = "private" })
        } }
        ui.onAllNodesWithText("Windows VM").assertCountEquals(1)
        ui.onNodeWithTag("memory-hero").assertIsDisplayed()
        ui.onNodeWithText("Storage C").assertExists()
        ui.onAllNodesWithTag("section-navigation").assertCountEquals(1)
        capture("$width-direct")
        ui.onNodeWithText("Refresh").performClick()
        ui.runOnIdle { Assert.assertEquals("refresh", target) }
        ui.onNodeWithText("Linked VMs").performClick()
        ui.runOnIdle { Assert.assertEquals("linked", target) }
        ui.onNodeWithText("Private server connections").performScrollTo().performClick()
        ui.runOnIdle { Assert.assertEquals("private", target) }
    }

    @Test fun directPhone() = direct(390)
    @Test fun directReadingsPopulateTheLiveMinuteWithoutLosingOlderSamples() {
        val packet = org.json.JSONObject("""{"cpu":14.1,"ram":42.0,"disks":{"C":60.0},"uptime":22222}""")
        var prior: io.github.mans230.rdpmonitor.core.model.Snapshot? = null
        for (t in 0..70 step 10) {
            prior = io.github.mans230.rdpmonitor.ui.directReading(packet.put("ts", 1700000000 + t), prior).snapshot
        }
        val latest = requireNotNull(prior)
        Assert.assertEquals(listOf(60,50,40,30,20,10,0), latest.liveHistory.map { it.secondsAgo })
        Assert.assertEquals(70, latest.history.first().secondsAgo)
        val repeated = io.github.mans230.rdpmonitor.ui.directReading(packet, latest).snapshot
        Assert.assertEquals(latest.liveHistory, repeated?.liveHistory)
    }
    @Test @Config(qualifiers = "w768dp-h1024dp-mdpi") fun directTablet() = direct(768)
    @Test fun liveAlertManifestDeclaresDataSync() {
        val activity = ui.activity
        val component = android.content.ComponentName(activity, io.github.mans230.rdpmonitor.alerting.LiveAlertService::class.java)
        val service = activity.packageManager.getServiceInfo(component, 0)
        Assert.assertEquals(android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, service.foregroundServiceType)
        Assert.assertFalse(service.exported)
    }

    private val sample = """{"hostname":"Windows VM","ts":1000,"uptime_s":22222,"sample_age":1,
        "cpu":{"pct":7.1},"ram":{"pct":42.0,"used":4200000000,"total":10000000000},
        "down_bps":33333,"up_bps":1030,"sessions":[null],"disks":[{"mount":"C","pct":60}],
        "points":[{"t":940,"c":12,"r":43},{"t":1000,"c":7.1,"r":42}]}"""

    private fun capture(name: String) {
        ui.waitForIdle()
        ui.runOnIdle {
            val view = ui.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            val path = File("build/reports/app-journeys/$name.png")
            path.parentFile!!.mkdirs()
            path.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private fun fleetJourney(width: Int) {
        ui.setContent {
            RdpTheme {
                GoogleHealthScreen(null, { decodeGoogleHealth(healthFixture()) },
                    { error("Unexpected acknowledgement") }, {}, {}, {}, {})
            }
        }
        ui.onNodeWithTag("google-health").assertExists()
        capture("$width-google-health")
        ui.onNodeWithTag("google-health").performScrollToNode(hasText("View incidents · 1 open"))
        ui.onNodeWithText("View incidents · 1 open").performClick()
        ui.onNodeWithTag("google-health").performScrollToNode(hasText("Disk full"))
        ui.onNodeWithText("Disk full").assertIsDisplayed()
        capture("$width-google-incidents")
    }

    @Test fun fleetPhone() = fleetJourney(390)
    @Test @Config(qualifiers = "w768dp-h1024dp-mdpi") fun fleetTablet() = fleetJourney(768)

    private fun journey(width: Int) {
        val decoded = decodeOverview(sample, 1001000)
        val now = System.currentTimeMillis()
        val state = decoded.copy(readingsAt = now, snapshot = requireNotNull(decoded.snapshot).copy(
            capturedAt = now, liveHistory = io.github.mans230.rdpmonitor.data.DemoData.snapshot().liveHistory))
        var signedIn by mutableStateOf(false)
        var selected by mutableStateOf(false)
        var page by mutableIntStateOf(0)
        val directory = decodeMachines("""{"email":"fixture@example.com","machines":[
            {"id":"local","name":"Office VM","online":true,"cpu":7.1,"ram":42},
            {"id":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","name":"Build VM","online":false}]}""")
        ui.setContent {
            RdpTheme {
                if (!signedIn) GoogleWelcome(false, null) { signedIn = true }
                else if (!selected) MachinePicker(directory, null,
                    { selected = it == "local" }, {}, { signedIn = false }, {}, health = {})
                else VmDashboard(state, null, {}, { selected = false }, { signedIn = false }, page, { page = it }, health = {})
            }
        }
        ui.onNodeWithText("Continue without Google").assertDoesNotExist()
        capture("$width-google-sign-in")
        ui.onNodeWithText("Continue with Google").performClick()
        ui.onNodeWithText("Servers").assertIsDisplayed()
        ui.onNodeWithText("No fresh reading").assertIsDisplayed()
        capture("$width-google-machines")
        ui.onNodeWithText("Office VM").performClick()
        ui.onNodeWithTag("page-title-Overview").assertIsDisplayed()
        ui.onNodeWithText("Server connections").assertDoesNotExist()
        ui.onNodeWithText("Protection").assertDoesNotExist()
        capture("$width-google-overview")
        ui.onNodeWithText("Compare").performScrollTo()
        capture("$width-google-live")
        ui.onNodeWithText("Resource history").performScrollTo().performClick()
        ui.onNodeWithText("Compare").assertIsDisplayed()
        ui.onNodeWithContentDescription("Go back").performClick()
        ui.onNodeWithText("Network & bandwidth").performScrollTo().performClick()
        ui.onNodeWithText("Download").assertIsDisplayed()
        ui.onNodeWithContentDescription("Go back").performClick()
        ui.onNodeWithText("Disks").performScrollTo().performClick()
        ui.onNodeWithText("Capacity").assertIsDisplayed()
        ui.onNodeWithContentDescription("Go back").performClick()
        ui.onNodeWithTag("shell-server").performClick()
        ui.onNodeWithText("Office VM").assertIsDisplayed()
        ui.onNodeWithText("Sign out").performClick()
        ui.onNodeWithText("Continue with Google").assertIsDisplayed()
    }

    @Test fun phone() = journey(390)
    @Test @Config(qualifiers = "w320dp-h740dp-mdpi")
    fun narrowActivityUsesFullWidthForEachField() {
        val event = Incident("run command BLOCKED", "sha256=1234567890abcdef", "12/20/26 1:36 AM · device time", true)
        ui.setContent { RdpTheme {
            androidx.compose.material3.Surface(color = androidx.compose.material3.MaterialTheme.colorScheme.background) {
                RecentActivity(listOf(event, Incident("backup now", "request=example", "11/27/26 1:56 AM · device time")))
            }
        } }
        val width = ui.onNodeWithTag("activity-events-list").fetchSemanticsNode().boundsInRoot.width
        val fields = listOf(event.title, event.detail, event.age).map {
            ui.onNodeWithText(it).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        }
        Assert.assertTrue(width > 0 && fields.all { it.width >= width - 1f })
        Assert.assertTrue(fields.zipWithNext().all { (a, b) -> a.bottom <= b.top })
        capture("320-activity-events")
    }
    @Test fun switchingVmChangesEveryTabAndToolTarget() {
        val health = decodeGoogleHealth(healthFixture())
        val ids = listOf("local", remoteVm)
        val rows = ids.mapIndexed { i, id -> Machine(id, health.machines.getValue(id).name, true, 10.0+i, 33.0) }
        val directory = MachineDirectory("", rows)
        var current by mutableStateOf<String?>(null)
        var toolTarget: String? = null
        ui.setContent { RdpTheme {
            val id = current
            if (id == null) MachinePicker(directory, null, { current = it }, {}, {}, {})
            else key(id) {
                var page by remember { mutableIntStateOf(0) }
                val vm = rows.single { it.id == id }
                val reading = remember(id) { decodeOverview(sample.replace("Windows VM", vm.name)
                    .replace("7.1", vm.cpu.toString()), 1001000) }
                VmDashboard(reading, null, {}, { current = null }, {}, page, { page = it },
                    name = vm.name, activity = health.onlyMachine(id), openTool = { toolTarget = "$id:$it" })
            }
        } }
        for (vm in rows) {
            ui.onNodeWithText(vm.name).performClick()
            ui.onAllNodesWithTag("section-navigation").assertCountEquals(1)
            ui.onNodeWithTag("memory-hero").assertIsDisplayed()
            ui.onNodeWithText("${vm.cpu}%").assertExists()
            ui.onNodeWithText(rows.single { it != vm }.name).assertDoesNotExist()
            ui.onNodeWithText("Bandwidth").performClick()
            ui.onNodeWithText("Transfer rates").assertExists()
            ui.onNodeWithText("Activity").performClick()
            ui.onNodeWithTag("page-title-Activity").assertIsDisplayed()
            ui.onNodeWithText(if (vm.id == remoteVm) "First contact" else "Disk alert").assertExists()
            ui.onNodeWithText(if (vm.id == remoteVm) "Disk alert" else "First contact").assertDoesNotExist()
            if (vm.id == remoteVm) capture("390-linked-activity")
            ui.onNodeWithText("Manage").performClick()
            ui.onNodeWithTag("page-title-Server tools").assertIsDisplayed()
            if (vm.id == remoteVm) capture("390-linked-manage")
            ui.onNodeWithText("Application watchdog").performScrollTo().performClick()
            ui.runOnIdle { Assert.assertEquals("${vm.id}:watchdog", toolTarget) }
            ui.onNodeWithTag("shell-server").performClick()
        }
    }
    @Test fun commandUsesPinnedHttpsAndValidatedArguments() {
        val token = "d".repeat(43)
        fun command(ticket: String) = setupCommand("https://127.0.0.1:18443", "X".repeat(460), ticket, "a".repeat(64))
        Assert.assertTrue(command(token).contains("--cacert monitor.pem"))
        Assert.assertTrue(command(token).contains("Get-FileHash"))
        Assert.assertTrue(command(token).contains("-Ticket '$token'"))
        Assert.assertTrue(runCatching { command("bad; injection") }.isFailure)
    }

    private fun addVm(width: Int) {
        var complete by mutableStateOf(false)
        ui.setContent { RdpTheme {
            if (complete) androidx.compose.material3.Text("Linked")
            else AddMachine({ Invitation("test command", false, 600) }, { if (it != "123456") throw Rejected(422) },
                { complete = true }, { error("Unexpected session expiry") })
        } }
        ui.onNodeWithText("Copy command").performClick()
        ui.onNodeWithText("Confirm VM").assertIsNotEnabled()
        capture("$width-google-add")
        ui.onNodeWithTag("vm-code").performTextInput("987654")
        ui.onNodeWithText("Confirm VM").performScrollTo().performClick()
        ui.onNodeWithText("That code didn’t match.", substring = true).assertExists()
        capture("$width-google-code-error")
        ui.onNodeWithTag("vm-code").performTextReplacement("123 456")
        ui.onNodeWithText("Confirm VM").performScrollTo().performClick()
        ui.onNodeWithText("Linked").assertExists()
    }
    private fun workspaceScreenshot(width: Int) {
        val health = decodeGoogleHealth(healthFixture())
        ui.setContent { RdpTheme {
            GoogleWorkspace(health, "synthetic-session", 120, go = { _, _ -> },
                back = {}, refresh = {}, options = {})
        } }
        ui.onNodeWithTag("workspace-search").assertExists()
        capture("$width-google-workspace")
    }
    @Test fun workspacePhone() = workspaceScreenshot(390)
    @Test @Config(qualifiers = "w768dp-h1024dp-mdpi") fun workspaceTablet() = workspaceScreenshot(768)
    @Test fun addPhone() = addVm(390)
    @Test @Config(qualifiers = "w768dp-h1024dp-mdpi") fun addTablet() = addVm(768)
    @Test @Config(qualifiers = "w768dp-h1024dp-mdpi") fun tablet() = journey(768)
    @Test fun viewSelectionAndBackoff() {
        Assert.assertEquals(listOf("summary", "history", "network", "summary"), (0..3).map(::monitorView))
        Assert.assertEquals(listOf(10, 10, 20, 40, 60, 60), (0..5).map(::pollSeconds))
        val full = decodeOverview(sample, 1001000).snapshot!!
        val summary = decodeOverview(sample.substringBefore(",\n        \"points\"") + "}", 1001000).snapshot!!
        Assert.assertEquals(full.copy(history = emptyList()), summary)
        Assert.assertEquals(2, full.history.size)
    }

    @Test fun resumeAfterLastDownload() {
        ui.setContent { RdpTheme {
            AddMachine({ Invitation(null, true, 120) }, {}, {}, {})
        } }
        ui.onNodeWithText("Copy command").assertDoesNotExist()
        ui.onNodeWithText("Setup has started.", substring = true).assertExists()
        ui.onNodeWithTag("vm-code").performTextInput("123456")
        ui.onNodeWithText("Confirm VM").assertIsEnabled()
    }
    @Test fun staleDataIsRejected() {
        Assert.assertTrue(runCatching { decodeOverview(sample, 1046000) }.isFailure)
        Assert.assertTrue(runCatching { decodeOverview(sample.replace("age\":1", "age\":46"), 1001000) }.isFailure)
    }
}
