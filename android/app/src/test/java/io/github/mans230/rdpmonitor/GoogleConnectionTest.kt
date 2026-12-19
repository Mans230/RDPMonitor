package io.github.mans230.rdpmonitor

import android.Manifest
import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GoogleConnectionTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val binding = googlePushBinding("synthetic-session")
    private val other = googlePushBinding("synthetic-other")
    private val registration get() = app.getSharedPreferences("google_incidents", Context.MODE_PRIVATE)

    @Test fun dataSaverPreservesBackoffAndSetsAMinimumMinuteForPolling() {
        assertEquals(listOf(10, 10, 20, 40, 60, 60), (0..5).map { monitorDelay(it, false) })
        assertEquals(List(6) { 60 }, (0..5).map { monitorDelay(it, true) })
    }

    @Test fun onlySuccessfulConsentedPostsAreRecordedAndPayloadIsDiscarded() {
        val message = mapOf("kind" to "opened", "binding" to binding, "body" to "private body",
            "vm" to "private machine", "token" to "synthetic-session")
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        registration.edit().clear().apply()
        receiveGooglePush(app, message, binding) { fail("Disabled") }
        registration.edit().putString("enabled", binding).apply()
        receiveGooglePush(app, message + ("binding" to other), binding) { fail("Stale") }
        receiveGooglePush(app, message + ("kind" to "unexpected"), binding) { fail("Unknown kind") }
        receiveGooglePush(app, message, binding) { throw SecurityException() }
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        receiveGooglePush(app, message, binding) { fail("Denied") }
        assertTrue(googleReceiptPreferences(app).all.isEmpty())

        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        var posts = 0
        receiveGooglePush(app, message, binding) { posts++ }
        assertEquals(1, posts)
        val only = googleNotifications(app, binding).single()
        assertEquals("opened", only.kind)
        assertTrue(only.at in 1..253402300799L)
        assertEquals(listOf("$binding\nopened:${only.at}"), googleReceiptPreferences(app).all.values.toList())
        assertTrue(googleNotifications(app, other).isEmpty())
    }

    @Test fun newestFirstBoundedAndIsolatedAcrossSessionChanges() {
        repeat(GOOGLE_RECEIPT_LIMIT + 10) {
            recordGoogleNotification(app, binding, "opened", 1700000000L + it)
        }
        val newest = 1700000000L + GOOGLE_RECEIPT_LIMIT + 9
        recordGoogleNotification(app, binding, "resolved", newest)
        val history = googleNotifications(app, binding)
        assertEquals(GOOGLE_RECEIPT_LIMIT, history.size)
        assertEquals(GoogleReceipt("resolved", newest), history.first())
        assertEquals(GoogleReceipt("opened", newest), history[1])
        assertEquals(GoogleReceipt("opened", 1700000011L), history.last())
        recordGoogleNotification(app, other, "resolved", 1700000100L)
        assertTrue(googleNotifications(app, binding).isEmpty())
        assertEquals(listOf(GoogleReceipt("resolved", 1700000100L)), googleNotifications(app, other))
        assertFalse(googleReceiptPreferences(app).all.toString().contains(binding))
    }

    @Test fun malformedOrOversizedHistoryCannotInjectDisplayTextOrInvalidDates() {
        recordGoogleNotification(app, binding, "opened", 0)
        recordGoogleNotification(app, binding, "resolved", Long.MAX_VALUE)
        recordGoogleNotification(app, binding, "other", 42)
        recordGoogleNotification(app, "synthetic-session", "opened", 42)
        val prefs = googleReceiptPreferences(app)
        assertTrue(prefs.all.isEmpty())
        prefs.edit().putString("receipts", "$binding\nprivate:123\nopened:-1\nresolved:9223372036854775807" +
            "\nresolved:99\nopened:bad").apply()
        assertEquals(listOf(GoogleReceipt("resolved", 99)), googleNotifications(app, binding))
        prefs.edit().putString("receipts", "$binding\n" + "opened:1\n".repeat(300)).apply()
        assertTrue(googleNotifications(app, binding).isEmpty())
    }

    @Test fun logoutClearsReceiptsAndLatePushCannotRepopulateThem() {
        assertFalse(googleDataSaver(app))
        saveGoogleDataSaver(app, true)
        recordGoogleNotification(app, binding, "opened", 123)
        // No real registration or Firebase calls in this fixture.
        registration.edit().clear().apply()
        clearGooglePush(app)
        receiveGooglePush(app, mapOf("binding" to binding, "kind" to "opened"), binding) { fail("Signed out") }
        assertTrue(googleReceiptPreferences(app).all.isEmpty())
        assertTrue(googleDataSaver(app))
        saveGoogleDataSaver(app, false)
        assertFalse(googleDataSaver(app))
    }

    @Test fun uncertainEvidenceIsExplicitAndRealZeroIsPreserved() {
        assertEquals("No response time available", googleConnectionQuality(null))
        assertEquals(googleConnectionQuality(null), googleConnectionQuality(-1))
        assertEquals("Fast · 0 ms", googleConnectionQuality(0))
        assertEquals("Fast · 299 ms", googleConnectionQuality(299))
        assertEquals("Moderate · 300 ms", googleConnectionQuality(300))
        assertEquals("Slow · 1000 ms", googleConnectionQuality(1000))
        assertEquals("Status unavailable", googleDeliveryStatus(null))
        assertEquals("Status unavailable", googleDeliveryStatus("private text"))
        assertEquals("Accepted by push provider", googleDeliveryStatus("accepted"))
        assertEquals("No registered devices", googleDeliveryStatus("no_devices"))
        assertEquals("Deferred for maintenance", googleDeliveryStatus("maintenance"))
        assertEquals("Alerts snoozed", googleDeliveryStatus("snoozed"))
    }
}
