package io.github.mans230.rdpmonitor.alerting

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import io.github.mans230.rdpmonitor.core.model.ServerProfile
import io.github.mans230.rdpmonitor.core.storage.DeviceStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AlertRuntimeTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val profile = ServerProfile("one", "Lab server", "https://lab.example.ts.net")

    @Test fun escalationAndRecoveryReplaceWarningWithPrivateOverviewIntent() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = context.getSystemService(NotificationManager::class.java)
        AlertNotifications.channels(context)
        val channels = mutableSetOf<String>()
        for (level in listOf(AlertLevel.Warning, AlertLevel.Critical, AlertLevel.Recovery)) {
            assertTrue(AlertNotifications.post(context, profile, AlertEvent("resources", level, "CPU changed")))
            val notice = manager.activeNotifications.single().notification
            channels += notice.channelId
            assertEquals(when (level) {
                AlertLevel.Critical -> NotificationManager.IMPORTANCE_HIGH
                AlertLevel.Recovery -> NotificationManager.IMPORTANCE_LOW
                else -> NotificationManager.IMPORTANCE_DEFAULT
            }, manager.getNotificationChannel(notice.channelId).importance)
            assertEquals("CPU changed", notice.extras.getString(Notification.EXTRA_TEXT))
            assertEquals(Notification.VISIBILITY_PRIVATE, notice.visibility)
            assertEquals(2, notice.actions.size)
            assertEquals("Open", notice.actions[0].title.toString())
            assertEquals("Snooze 1h", notice.actions[1].title.toString())
            assertTrue(notice.contentIntent.isImmutable)
            val intent = shadowOf(notice.contentIntent).savedIntent
            assertEquals(AlertNotifications.OVERVIEW, intent.component!!.className)
            assertEquals(profile.id, intent.getStringExtra("profile"))
            assertFalse(context.packageManager.getActivityInfo(intent.component!!, 0).exported)
        }
        assertEquals(3, channels.size)
        AlertNotifications.clear(context, profile.id)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun deniedPermissionDoesNotPost() {
        shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        AlertNotifications.channels(context)
        assertFalse(AlertNotifications.post(context, profile, AlertEvent("resources", AlertLevel.Warning, "RAM high")))
        assertTrue(context.getSystemService(NotificationManager::class.java).activeNotifications.isEmpty())
    }

    @Test fun periodicWorkIsUniqueConstrainedAndCancelledByLogout() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        PhoneAlerts.prefs(context).edit().putString("enabled", profile.id).putString("id", profile.id).apply()
        val wm = WorkManager.getInstance(context)
        AlertWork.schedule(context); AlertWork.schedule(context)
        val work = wm.getWorkInfosForUniqueWork(AlertWork.NAME).get().single()
        assertEquals(TimeUnit.MINUTES.toMillis(15), work.periodicityInfo!!.repeatIntervalMillis)
        assertEquals(NetworkType.CONNECTED, work.constraints.requiredNetworkType)
        assertTrue(work.constraints.requiresBatteryNotLow())
        DeviceStore(context).clearSession("another-server")
        assertEquals(profile.id, PhoneAlerts.enabledId(context))
        DeviceStore(context).clearSessions()
        assertNull(PhoneAlerts.enabledId(context))
        assertEquals(WorkInfo.State.CANCELLED, wm.getWorkInfoById(work.id).get()!!.state)
    }

    @Test fun summaryAppearsOnlyAcrossMultipleServersAndOpensTheFirstProfile() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        AlertNotifications.channels(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        AlertNotifications.summary(context, listOf(AlertSummaryItem("Lab", "CPU high", profile.id)))
        assertTrue(manager.activeNotifications.none { it.tag == "phone-alert-summary" })
        AlertNotifications.summary(context, listOf(
            AlertSummaryItem("Lab", "CPU high", profile.id),
            AlertSummaryItem("Edge", "Disk full", "edge"),
        ))
        val notice = manager.activeNotifications.single { it.tag == "phone-alert-summary" }.notification
        assertEquals("2 alerts across 2 servers", notice.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel(notice.channelId).importance)
        assertEquals(AlertNotifications.OVERVIEW, shadowOf(notice.contentIntent).savedIntent.component!!.className)
        assertEquals(profile.id, shadowOf(notice.contentIntent).savedIntent.getStringExtra("profile"))
        AlertNotifications.clear(context, null)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun quietHoursHandleMidnightAndDaytimeWindows() {
        val overnight = PhoneQuietHours(enabled = true, startMinute = 22 * 60, endMinute = 7 * 60)
        assertTrue(overnight.includes(22 * 60))
        assertTrue(overnight.includes(23 * 60 + 59))
        assertTrue(overnight.includes(0))
        assertTrue(overnight.includes(6 * 60 + 59))
        assertFalse(overnight.includes(7 * 60))
        assertFalse(overnight.includes(12 * 60))
        val daytime = PhoneQuietHours(enabled = true, startMinute = 9 * 60, endMinute = 17 * 60)
        assertTrue(daytime.includes(9 * 60))
        assertFalse(daytime.includes(17 * 60))
        assertFalse(PhoneQuietHours(enabled = false, startMinute = 0, endMinute = 23 * 60).includes(12 * 60))
    }

    @Test fun disablingASubscriptionClearsItsIncidentBook() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val store = DeviceStore(context)
        assertTrue(store.useLocalOwner())
        store.save(profile)
        val owner = store.accountOwner()!!
        PhoneAlerts.prefs(context).edit().putString("subscriptions",
            """{"one":{"profileId":"one","name":"Lab server","origin":"https://lab.example.ts.net","owner":"$owner","generation":"g","book":{"active":{"resources":{"level":"Warning","since":1,"lastObserved":1,"detail":"CPU 99%"}}}}}""").commit()
        assertTrue(PhoneAlerts.state(context, profile).book.active.isNotEmpty())
        PhoneAlerts.disable(context, profile)
        assertNull(PhoneAlerts.enabledId(context))
        assertTrue(PhoneAlerts.state(context, profile).book.active.isEmpty())
    }

    @Test fun lateWorkerAndServiceStartsAfterDisableDoNotPollOrPromote() {
        val service = Robolectric.buildService(LiveAlertService::class.java).create()
        try {
            assertEquals(Service.START_NOT_STICKY, service.get().onStartCommand(Intent(), 0, 1))
            assertTrue(shadowOf(service.get()).isStoppedBySelf)
            assertFalse(LiveAlertService.running.value)
            val worker = TestListenableWorkerBuilder<AlertWorker>(context).build()
            assertEquals(ListenableWorker.Result.success(), runBlocking { worker.doWork() })
            assertFalse(PhoneAlerts.prefs(context).contains("checked"))
            assertTrue(context.getSystemService(NotificationManager::class.java).activeNotifications.isEmpty())
        } finally { service.destroy() }
    }
}
