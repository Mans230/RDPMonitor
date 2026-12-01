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
            assertTrue(notice.actions.isNullOrEmpty())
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
