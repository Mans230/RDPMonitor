package io.github.mans230.rdpmonitor.alerting

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.annotation.RequiresApi
import androidx.core.app.ServiceCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

internal object AlertWork {
    const val NAME = "phone-alert-check"
    fun schedule(context: Context) {
        val request = PeriodicWorkRequestBuilder<AlertWorker>(15, TimeUnit.MINUTES)
            .setInitialDelay(15, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresBatteryNotLow(true).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, request)
    }
    fun cancel(context: Context) { WorkManager.getInstance(context).cancelUniqueWork(NAME) }
}

class AlertWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = when (PhoneAlerts.check(applicationContext)) {
        CheckResult.Failed -> Result.retry()
        CheckResult.Checked, CheckResult.Disabled -> Result.success()
    }
}

class LiveAlertService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var poll: Job? = null
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = PhoneAlerts.enabledId(this)
        if (id == null) { stopSelf(startId); return START_NOT_STICKY }
        AlertNotifications.channels(this)
        if (!AlertNotifications.allowed(this)) { stopSelf(startId); return START_NOT_STICKY }
        try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
            // The Google overlay also declares a non-foreground push service. Check
            // LiveAlertService's merged dataSync type in GoogleMonitorTest.
            @Suppress("ForegroundServiceType")
            ServiceCompat.startForeground(this, AlertNotifications.LIVE_ID, AlertNotifications.live(this, id), type)
        } catch (_: SecurityException) {
            stopSelf(startId); return START_NOT_STICKY
        } catch (_: IllegalStateException) {
            // Background-start restriction / exhausted data-sync budget. Work remains scheduled.
            stopSelf(startId); return START_NOT_STICKY
        }
        running.value = true
        if (poll?.isActive != true) poll = scope.launch {
            var interval = 30_000L
            while (isActive) {
                when (PhoneAlerts.check(applicationContext)) {
                    CheckResult.Disabled -> { stopSelf(); return@launch }
                    CheckResult.Checked -> interval = 30_000L
                    CheckResult.Failed -> interval = (interval * 2).coerceAtMost(15 * 60_000L)
                }
                val powerSave = getSystemService(PowerManager::class.java).isPowerSaveMode
                delay(if (powerSave) interval.coerceAtLeast(120_000L) else interval)
            }
        }
        return START_NOT_STICKY
    }

    // Android 15+ limits background dataSync time. Never restart an FGS from the worker or boot.
    @RequiresApi(35)
    override fun onTimeout(startId: Int) { stopSelf() }

    @RequiresApi(36)
    override fun onTimeout(startId: Int, fgsType: Int) { stopSelf() }
    override fun onDestroy() {
        scope.cancel(); running.value = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
    internal companion object { val running = MutableStateFlow(false) }
}
