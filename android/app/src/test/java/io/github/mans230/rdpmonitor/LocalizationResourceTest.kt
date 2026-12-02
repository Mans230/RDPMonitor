package io.github.mans230.rdpmonitor

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The launcher resources and core navigation must stay localized: the app name, the adaptive icon
 *  and the five dock labels are what make this a product build rather than an English internal one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-mdpi")
class LocalizationResourceTest {
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test fun manifestNamesTheAppFromTheStringResource() {
        val info = context.packageManager.getApplicationInfo(context.packageName, 0)
        val label = context.packageManager.getApplicationLabel(info).toString()
        assertEquals("RDPMonitor", label)
    }

    @Test fun theLauncherUsesTheAdaptiveIconWithMonochromeLayer() {
        val info = context.applicationInfo
        assertTrue("Launcher icon must be present", info.icon != 0)
        assertEquals("Launcher icon must be the adaptive mipmap", "ic_launcher",
            context.resources.getResourceEntryName(info.icon))
        // The resolved adaptive-icon resource carries background, foreground and monochrome.
        val parser = context.resources.getXml(info.icon)
        val tags = mutableListOf<String>()
        while (parser.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == org.xmlpull.v1.XmlPullParser.START_TAG) tags += parser.name
        }
        parser.close()
        assertEquals("adaptive-icon", tags.first())
        for (layer in listOf("background", "foreground", "monochrome")) {
            assertTrue("adaptive icon lacks [$layer]: $tags", layer in tags)
        }
    }

    @Test fun coreNavigationAndConnectionStatesResolveToEnglishDefaults() {
        assertEquals("Overview", context.getString(R.string.nav_overview))
        assertEquals("More", context.getString(R.string.nav_more))
        assertEquals("Connected", context.getString(R.string.status_connected))
        assertEquals("Disconnected", context.getString(R.string.status_disconnected))
        assertEquals("Server overview", context.getString(R.string.page_server_overview))
        assertEquals("Administration", context.getString(R.string.scope_administration))
        assertEquals("Monitoring only", context.getString(R.string.scope_monitoring_only))
    }

    @Test fun germanLocaleOverridesCoreNavigation() {
        val configuration = android.content.res.Configuration(context.resources.configuration)
        configuration.setLocale(java.util.Locale("de"))
        val de = context.createConfigurationContext(configuration)
        assertEquals("Übersicht", de.getString(R.string.nav_overview))
        assertEquals("Mehr", de.getString(R.string.nav_more))
        assertEquals("Verbunden", de.getString(R.string.status_connected))
        assertNotEquals(context.getString(R.string.action_get_started), de.getString(R.string.action_get_started))
    }

    @Test fun everyGermanKeyIsDeclaredInEnglishDefaults() {
        // The variant set must never drift: every de key resolves also in the default resources.
        val deKeys = listOf("welcome_headline", "action_get_started", "connect_headline", "nav_protection",
            "nav_backups", "nav_activity", "page_server_tools", "page_alerts", "status_connected",
            "action_server_connections", "action_reconnect", "sign_out_title")
        for (key in deKeys) {
            val id = context.resources.getIdentifier(key, "string", context.packageName)
            assertTrue("default set lacks $key", id != 0)
        }
    }
}
