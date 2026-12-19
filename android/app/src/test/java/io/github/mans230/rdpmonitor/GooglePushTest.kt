package io.github.mans230.rdpmonitor

import android.Manifest
import android.app.Notification
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GooglePushTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("google_incidents", Context.MODE_PRIVATE)
    private val binding = googlePushBinding("a")
    private val opened = mapOf("binding" to binding, "kind" to "opened", "body" to "private server")

    @Test fun ignoresStaleMessagesAndRequiresConsentAndPermission() {
        assertEquals("Txue8qnRRZ12CM9nQqj42ScFp5SdsfNlmpykn7_01yU", binding)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        prefs.edit().clear().apply()
        assertNull(googlePushNotification(app, opened, binding))
        prefs.edit().putString("enabled", binding).apply()
        assertNull(googlePushNotification(app, opened, googlePushBinding("other")))
        assertNull(googlePushNotification(app, opened - "binding", binding))
        assertNull(googlePushNotification(app, opened + ("kind" to "unknown"), binding))
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertNull(googlePushNotification(app, opened, binding))
    }

    @Test fun genericPrivateNotificationsUseOnlyLocalCopy() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        prefs.edit().putString("enabled", binding).apply()
        for (kind in listOf("opened", "resolved")) {
            val alert = requireNotNull(googlePushNotification(app, opened + ("kind" to kind), binding))
            assertEquals(Notification.VISIBILITY_PRIVATE, alert.visibility)
            assertNotNull(alert.contentIntent)
            assertEquals("RDPMonitor", alert.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertEquals("An incident $kind. Check My VMs for details.",
                alert.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            assertFalse(alert.extras.toString().contains("private server"))
        }
        prefs.edit().clear().apply()
        assertNull(googlePushNotification(app, opened, binding))
    }
}
