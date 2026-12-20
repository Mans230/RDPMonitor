package io.github.mans230.rdpmonitor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import io.github.mans230.rdpmonitor.feature.more.Feature
import io.github.mans230.rdpmonitor.core.storage.DeviceStore
import io.github.mans230.rdpmonitor.core.model.ServerProfile
import android.content.Context
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File

/** Real Compose screens and callbacks, isolated app storage, no server credentials/network actions. */
internal fun androidx.compose.ui.test.junit4.AndroidComposeTestRule<*, MainActivity>.enterPrivateTools() {
    if (BuildConfig.DIRECT_PHONE) {
        onAllNodesWithText("Windows VM").assertCountEquals(1)
        onNodeWithText("Private server connections").performScrollTo().performClick()
        onNodeWithText("Windows VM").assertDoesNotExist()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppJourneyTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    @org.junit.Before fun enterTools() = ui.enterPrivateTools()
    private val model get() = ViewModelProvider(ui.activity)[RdpViewModel::class.java]

    private fun preview() { ui.runOnIdle { model.preview() }; ui.waitForIdle() }

    @Test fun installedLauncherHasOneWorkspace() {
        val context = ui.activity
        val pm = context.packageManager
        val launcher = pm.getLaunchIntentForPackage(context.packageName)
        org.junit.Assert.assertEquals(MainActivity::class.java.name, launcher?.component?.className)
        if (BuildConfig.GOOGLE_MONITOR) {
            val activities = pm.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_ACTIVITIES).activities
            org.junit.Assert.assertFalse(requireNotNull(activities).any { it.name.endsWith(".GoogleMonitorActivity") })
        }
    }

    @Test fun originalEntryKeepsGoogleVmsAvailableWithoutGrantingServerAccess() {
        ui.onNodeWithText("Continue without Google").performClick()
        ui.onNodeWithText("Explore offline demo").assertDoesNotExist()
        if (BuildConfig.GOOGLE_MONITOR && BuildConfig.RELAY_ORIGIN.isBlank()) {
            ui.onNodeWithText("Linked VMs").performSemanticsAction(SemanticsActions.OnClick)
            ui.waitUntil(10000) { ui.onAllNodesWithText("Continue with Google").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("onboarding-heading").assertTextEquals("RDPMonitor").assertIsDisplayed()
            ui.onNodeWithText("Continue with Google").assertIsDisplayed()
            ui.onNodeWithContentDescription("Go back").performClick()
            ui.onNodeWithText("Linked VMs").assertExists()
            ui.runOnIdle {
                org.junit.Assert.assertNull(org.robolectric.Shadows.shadowOf(ui.activity).nextStartedActivity)
            }
        }
        ui.runOnIdle { check(!model.state.value.connected && model.state.value.snapshot == null) }
    }
    private fun workspace(text: String) {
        ui.onNodeWithTag("app-content").performScrollToNode(hasText(text))
        ui.onNodeWithText(text).assertIsDisplayed()
        alignWorkspace(ui.onNodeWithText(text))
    }
    private fun alignWorkspace(node: SemanticsNodeInteraction) {
        val delta = node.fetchSemanticsNode().boundsInRoot.top - ui.onNodeWithTag("app-content").fetchSemanticsNode().boundsInRoot.top
        if (delta > 0) ui.onNodeWithTag("app-content").performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, delta) }
        ui.waitForIdle()
    }
    private fun dock(label: String) {
        if (label in setOf("Protection", "Backups")) {
            dock("Manage"); workspace(label); ui.onNodeWithText(label).performClick(); return
        }
        val tab = if (label == "More") "Manage" else label
        ui.onNodeWithTag("section-navigation").assertIsDisplayed()
        ui.onNode(hasText(tab) and hasClickAction() and hasAnyAncestor(hasTestTag("section-navigation"))).performClick()
    }
    private fun screenshot(name: String) {
        ui.waitForIdle()
        // Draw the real decor view: PixelCopy captureToImage does not complete on Windows RNG.
        lateinit var bitmap: Bitmap
        ui.runOnIdle {
            val dialog = ShadowDialog.getLatestDialog()
            val view = if (dialog?.isShowing == true) dialog.window!!.decorView else ui.activity.window.decorView
            check(view.width > 0 && view.height > 0)
            bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
        }
        val output = File("build/reports/app-journeys/$name.png").apply { parentFile!!.mkdirs() }
        output.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun phoneAlertsInPreviewCannotStartMonitoring() {
        preview(); dock("More"); workspace("Alerts")
        ui.onNodeWithText("Alerts").performClick()
        ui.onNodeWithTag("page-title-Alerts").assertIsDisplayed()
        ui.onNodeWithText("Enable background alerts").assertIsNotEnabled()
        ui.onNodeWithText("Send test notification").assertIsNotEnabled()
        screenshot("390-phone-alerts")
        workspace("Server Telegram alert settings")
        ui.onNodeWithText("Server Telegram alert settings").performClick()
        ui.onNodeWithTag("page-title-Settings & alerts").assertIsDisplayed()
    }

    @Test fun bottomNavigationRemainsReachableDuringFlingAndRapidSwitches() {
        preview()
        dock("More")
        ui.onNodeWithTag("app-content").performTouchInput { swipeUp(durationMillis = 180) }
        ui.onNodeWithTag("section-navigation").assertIsDisplayed()
        dock("Backups")
        ui.onNodeWithTag("app-content").performScrollToIndex(0)
        dock("Protection"); dock("Overview"); dock("More"); dock("Overview")
        ui.onNodeWithTag("page-title-Overview").assertIsDisplayed()
        val content = ui.onNodeWithTag("app-content").fetchSemanticsNode().boundsInRoot
        val navigation = ui.onNodeWithTag("section-navigation").fetchSemanticsNode().boundsInRoot
        check(content.bottom <= navigation.top + 1f)
        screenshot("390-motion-navigation")
    }
    @Test fun serverChooserReturnsToMonitorInsteadOfForcingLogin() {
        preview()
        ui.onNodeWithContentDescription("Server connections").performClick()
        ui.onNodeWithContentDescription("Go back").assertIsDisplayed().performClick()
        ui.onNodeWithTag("page-title-Overview").assertExists()
        ui.runOnIdle { check(model.state.value.demo); check(!model.state.value.connectionScreen) }
        screenshot("390-overview")
    }
    @Test fun defaultHeadingsHaveVisibleInkOnTransparentDarkSurfaces() {
        preview()
        val bounds = ui.onNodeWithTag("page-title-Overview").fetchSemanticsNode().boundsInRoot
        lateinit var bitmap: Bitmap
        ui.runOnIdle { val view = ui.activity.window.decorView; bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888); view.draw(Canvas(bitmap)) }
        var readable = 0
        for (y in bounds.top.toInt().coerceAtLeast(0) until bounds.bottom.toInt().coerceAtMost(bitmap.height)) {
            for (x in bounds.left.toInt().coerceAtLeast(0) until bounds.right.toInt().coerceAtMost(bitmap.width)) {
                val pixel = bitmap.getPixel(x, y)
                if (Color.red(pixel) > 150 && Color.green(pixel) > 150 && Color.blue(pixel) > 150) readable++
            }
        }
        check(readable > 15) { "Dark default text became invisible on the transparent app surface." }
    }
    @Test fun welcomeOffersBothChoicesWithoutGrantingAccess() {
        ui.onNodeWithText("Continue without Google").assertIsDisplayed()
        ui.onNodeWithText("Continue with Google").assertIsDisplayed()
        ui.onNodeWithText("Explore offline demo").assertDoesNotExist()
        screenshot("390-welcome")
        ui.runOnIdle { check(!model.state.value.connected); check(model.state.value.review == null) }
    }
    @Test fun localOwnerSurvivesWorkspaceChangesWithoutSharingSavedServers() {
        val preferences = ui.activity.getSharedPreferences("app_identity", Context.MODE_PRIVATE)
        val store = DeviceStore(ui.activity)
        ui.runOnIdle {
            preferences.edit().clear().commit()
            store.save(ServerProfile(id = "legacy", name = "Private connector", origin = "https://private.tail.ts.net"))
            check(store.useLocalOwner())
            val local = checkNotNull(store.accountOwner())
            java.util.UUID.fromString(local.removePrefix("local:"))
            check(DeviceStore(ui.activity).accountOwner() == local)
            check(store.profiles().single().id == "legacy")
            preferences.edit().putString("connector_owner", "google-subject-one").commit()
            check(store.profiles().isEmpty())
            store.save(ServerProfile(id = "first", name = "Account one", origin = "https://one.tail.ts.net"))
            preferences.edit().putString("connector_owner", "google-subject-two").commit()
            check(store.profiles().isEmpty())
            check(store.useLocalOwner())
            check(store.accountOwner() == local && store.profiles().single().id == "legacy")
            preferences.edit().putString("connector_owner", "google-subject-one").commit()
            check(store.profiles().single().id == "first")
        }
    }

    private fun everySectionAt(width: Int) {
        preview()
        listOf("dark", "light").forEachIndexed { index, theme ->
            if (index == 1) {
                dock("Overview"); ui.onNodeWithTag("app-content").performScrollToIndex(0)
                ui.onNodeWithContentDescription("Toggle theme").performClick()
            }
            Feature.entries.forEach { feature ->
                dock("More")
                if (feature == Feature.entries.first()) {
                    ui.onNodeWithTag("app-content").performScrollToIndex(0)
                    screenshot("$width-contextual-more-$theme")
                }
                if (feature !in setOf(Feature.Protection, Feature.Backups, Feature.RdpAccess, Feature.Cloud, Feature.Commands, Feature.Updates, Feature.Access, Feature.Settings)) {
                    workspace("Advanced tools")
                    ui.onNodeWithText("Advanced tools").performClick()
                }
                ui.onNodeWithTag("app-content").performScrollToNode(hasTestTag("feature-${feature.name}"))
                ui.onNodeWithTag("feature-${feature.name}").performClick()
                ui.onNodeWithTag("page-title-Overview").assertDoesNotExist()
                ui.onNodeWithTag("page-title-${feature.title}").assertIsDisplayed()
                ui.onNodeWithTag("page-title-${feature.title}").assertIsDisplayed()
                alignWorkspace(ui.onNodeWithTag("page-title-${feature.title}"))
                ui.onNodeWithTag("section-navigation").assertIsDisplayed()
                screenshot(if (theme == "dark") "$width-section-${feature.name}" else "$width-light-section-${feature.name}")
                ui.runOnIdle { check(model.state.value.snapshot != null); check(!model.state.value.connectionScreen) }
                ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
                ui.onNodeWithText("Server tools").assertIsDisplayed()
            }
        }
        dock("Overview"); ui.onNodeWithTag("app-content").performScrollToIndex(0)
        ui.onNodeWithContentDescription("Toggle theme").performClick()
    }

    @Test fun everySectionOpensAndReturnsWithoutLosingTheServer() = everySectionAt(390)
    @Test @Config(qualifiers = "w320dp-h740dp-mdpi") fun everySectionAt320() = everySectionAt(320)
    @Test @Config(qualifiers = "w768dp-h1024dp-mdpi") fun everySectionAt768() = everySectionAt(768)

    @Test fun navigationStaysVisibleAndEachDestinationStartsWithoutOverview() {
        preview()
        workspace("Server uptime")
        ui.onNodeWithText("Server uptime").assertIsDisplayed()
        ui.onNodeWithText("1d 0h 0m").assertIsDisplayed()
        workspace("Latest backup result")
        ui.onNodeWithText("Server functions").assertDoesNotExist()
        dock("Backups")
        ui.onNodeWithTag("page-title-Backups").assertIsDisplayed()
        ui.onNodeWithTag("page-title-Overview").assertDoesNotExist()
        workspace("Back up selected folders")
        dock("Protection")
        ui.onNodeWithTag("page-title-Protection").assertIsDisplayed()
        ui.onNodeWithTag("page-title-Backups").assertDoesNotExist()
        dock("More")
        ui.onNodeWithText("Server tools").assertIsDisplayed()
        workspace("Network & bandwidth")
        ui.onNodeWithText("Network & bandwidth").performClick()
        ui.onNodeWithTag("page-title-Bandwidth").assertIsDisplayed()
        ui.onNodeWithTag("page-title-Overview").assertDoesNotExist()
        screenshot("390-bandwidth-page")
        dock("Overview")
        ui.onNodeWithTag("page-title-Overview").assertIsDisplayed()
        ui.onNodeWithTag("section-navigation").assertIsDisplayed()
    }

    @Test fun overviewOpensNetworkAndAppsDisplaysTheSelectedGroup() {
        preview()
        workspace("Network & bandwidth")
        ui.onNodeWithText("Network & bandwidth").performClick()
        workspace("Live network")
        ui.onNodeWithText("Download").assertIsDisplayed()
        ui.onNodeWithText("Upload").assertIsDisplayed()
        dock("Activity")
        ui.onNodeWithText("Apps").performClick()
        workspace("Running apps")
        ui.onNodeWithTag("app-content").performScrollToNode(hasTestTag("running-app-pythonw.exe"))
        screenshot("390-running-apps")
        ui.onNodeWithTag("running-app-pythonw.exe").performClick()
        ui.onNodeWithText("Working set / installed RAM").assertExists()
        ui.onNodeWithText("Done").performClick()
    }

    @Test fun storageDisksOpenFromManageWithVolumesFolderSizesAndUnknownWorkingDirectories() {
        preview()
        dock("More")
        workspace("Storage & disks")
        ui.onNodeWithText("Storage & disks").performClick()
        ui.onNodeWithTag("page-title-Disk").assertIsDisplayed()
        ui.onNodeWithText("DISK · SAMPLE DATA").assertExists()
        ui.onNodeWithTag("disk-volume-0").assertExists()
        ui.onNodeWithText("Disk performance").assertExists()
        workspace("What's inside")
        ui.onNodeWithText("Windows").assertExists()
        workspace("Process working directories")
        ui.onNodeWithText("Unknown — access denied").assertExists()
        screenshot("390-disk")
        ui.runOnIdle { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("Server tools").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "w768dp-h1024dp-mdpi") fun storageDisksLayoutAtTabletWidth() {
        preview()
        dock("More")
        workspace("Storage & disks")
        ui.onNodeWithText("Storage & disks").performClick()
        ui.onNodeWithTag("page-title-Disk").assertIsDisplayed()
        workspace("Process working directories")
        ui.onNodeWithText("pythonw.exe").assertExists()
        screenshot("768-disk")
        ui.onNodeWithTag("section-navigation").assertIsDisplayed()
    }

    @Test fun serverFilesOpenNativelyFromNetworkInDemo() {
        preview()
        workspace("Network & bandwidth")
        ui.onNodeWithText("Network & bandwidth").performClick()
        workspace("Server files")
        ui.onNodeWithText("Server files").performClick()
        ui.onNodeWithTag("page-title-Server files").assertIsDisplayed()
        ui.onNodeWithText("Connect to a real server to transfer files.").assertIsDisplayed()
        ui.onNodeWithText("Upload file").assertDoesNotExist()
    }

    @Test fun demoCannotRunDiagnosticsOrServerActions() {
        preview(); dock("More"); workspace("Advanced tools"); ui.onNodeWithText("Advanced tools").performClick(); workspace("Diagnostics"); ui.onNodeWithText("Diagnostics").performClick()
        workspace("Run diagnostic")
        ui.onNodeWithText("Run diagnostic").assertIsNotEnabled()
        screenshot("390-diagnostics-demo")
        dock("Backups"); workspace("Back up selected folders")
        ui.onNodeWithText("Back up selected folders").assertIsNotEnabled()
        ui.runOnIdle { check(!model.state.value.actionBusy); check(model.state.value.review == null) }
    }
    @Test fun backupNumbersStayWithTheirRunArchiveAndRetentionLabels() {
        preview(); dock("Backups"); workspace("Latest backup result")
        ui.onNodeWithText("Files processed in the latest run").assertIsDisplayed()
        ui.onNodeWithText("42").assertIsDisplayed()
        ui.onNodeWithText("No job running").assertExists()
        workspace("Local archives")
        ui.onNodeWithTag("archive-0").performClick()
        ui.onNodeWithText("Size").assertIsDisplayed()
        ui.onNodeWithText("500 MiB").assertIsDisplayed()
        ui.onNodeWithText("Exact bytes").assertIsDisplayed()
        ui.onNodeWithText("524,288,000").assertIsDisplayed()
        ui.onNode(hasText("Done") and hasClickAction()).assertIsEnabled()
        screenshot("390-backup-archive-sheet")
        ui.onNode(hasText("Done") and hasClickAction()).performClick()
        ui.onNodeWithText("Worker").assertDoesNotExist()
        screenshot("390-backup-archives")
        workspace("Local retention")
        ui.onNodeWithText("3 copies maximum").assertIsDisplayed()
        screenshot("390-backup-plan")
        workspace("Back up selected folders"); ui.onNodeWithText("Back up selected folders").assertIsNotEnabled()
    }

    @Test @Config(qualifiers = "w320dp-h740dp-mdpi") fun narrowPhoneCanReachWorkspaceAndAppearance() {
        preview(); screenshot("320-overview")
        workspace("Memory"); screenshot("320-workspace")
        dock("Overview")
        ui.onNodeWithTag("app-content").performScrollToIndex(0)
        dock("More"); workspace("Appearance")
        ui.onNodeWithText("Appearance").performClick()
        ui.onNodeWithText("Choose background image").assertIsDisplayed()
        ui.onNodeWithText("Remove background").assertIsNotEnabled()
        screenshot("320-appearance")
        ui.onNode(hasText("Done") and hasClickAction()).performClick()
        dock("Backups"); workspace("Backup policy"); screenshot("320-backup-policy")
        workspace("Local archives"); screenshot("320-backup-archives")
    }

    @Test @Config(qualifiers = "w768dp-h1024dp-mdpi") fun tabletShowsResourcesAndWorkspace() {
        preview(); screenshot("768-overview")
        workspace("Memory"); screenshot("768-workspace")
        dock("Backups"); workspace("Backup policy"); screenshot("768-backup-policy")
        workspace("Local retention"); screenshot("768-backup-plan")
    }

    private fun cossThemes(width: Int) {
        preview()
        listOf("dark", "light").forEachIndexed { index, theme ->
            dock("Overview")
            ui.onNodeWithTag("app-content").performScrollToIndex(0)
            if (index == 1) ui.onNodeWithContentDescription("Toggle theme").performClick()
            screenshot("$width-coss-overview-$theme")
            dock("Backups"); workspace("Backup policy"); screenshot("$width-coss-backups-$theme")
            dock("Activity")
            ui.onNodeWithTag("page-title-Activity").assertIsDisplayed()
            ui.onNodeWithText("Processes").performClick()
            screenshot("$width-coss-processes-$theme")
            val contentBounds = ui.onNodeWithTag("app-content").fetchSemanticsNode().boundsInRoot
            val navigationBounds = ui.onNodeWithTag("section-navigation").fetchSemanticsNode().boundsInRoot
            check(contentBounds.bottom <= navigationBounds.top + 1f) { "Navigation overlapped the scrolling viewport." }
            ui.onNodeWithTag("section-navigation").assertIsDisplayed()
            workspace("Search process name or PID")
            ui.onNode(hasSetTextAction()).performTextInput("missing-process")
            workspace("No matching processes.")
            ui.onNodeWithText("Clear filters").performClick()
            ui.onNodeWithTag("process-3320").assertExists()
            workspace("Review end action")
            ui.onNodeWithText("Review end action").assertIsNotEnabled()
            val lastActionBounds = ui.onNodeWithText("Review end action").fetchSemanticsNode().boundsInRoot
            check(lastActionBounds.bottom <= navigationBounds.top + 1f) { "Navigation covered the final process action." }
        }
        dock("Overview"); ui.onNodeWithTag("app-content").performScrollToIndex(0)
        ui.onNodeWithContentDescription("Toggle theme").performClick()
    }
    @Test fun cossPagesAt390InBothThemes() = cossThemes(390)
    @Test @Config(qualifiers = "w320dp-h740dp-mdpi") fun cossPagesAt320InBothThemes() = cossThemes(320)
    @Test @Config(qualifiers = "w768dp-h1024dp-mdpi") fun cossPagesAt768InBothThemes() = cossThemes(768)
}
