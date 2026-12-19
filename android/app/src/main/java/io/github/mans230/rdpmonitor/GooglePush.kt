package io.github.mans230.rdpmonitor

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import io.github.mans230.rdpmonitor.alerting.AlertNotifications
import io.github.mans230.rdpmonitor.core.storage.DeviceStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest
import java.util.Base64

private const val CHANNEL = "google_incidents"
private const val NOTIFICATION = 7040
private const val SYNC = "google-push-sync"
private const val ENABLED = "enabled"
private const val REMOVE = "remove"
private val registrationLock = Mutex()
private val notificationLock = DeviceStore.googleDataLock

// Match the relay's one-way tag. Neither the session nor its database key goes into FCM.
internal fun googlePushBinding(token: String): String {
    val sha = MessageDigest.getInstance("SHA-256")
    val digest = sha.digest(token.toByteArray()).joinToString("") { "%02x".format(it) }
    return Base64.getUrlEncoder().withoutPadding().encodeToString(sha.digest("push-v1:$digest".toByteArray()))
}

private fun preferences(context: Context) = context.getSharedPreferences(CHANNEL, Context.MODE_PRIVATE)

internal fun googlePushEnabled(context: Context, binding: String) =
    preferences(context).getString(ENABLED, null) == binding

internal fun googlePushAllowed(context: Context) = AlertNotifications.allowed(context) &&
    NotificationManagerCompat.from(context).getNotificationChannel(CHANNEL)?.importance !=
        NotificationManager.IMPORTANCE_NONE

internal fun syncGooglePush(context: Context) {
    val work = OneTimeWorkRequestBuilder<GooglePushWorker>()
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .build()
    WorkManager.getInstance(context).enqueueUniqueWork(SYNC, ExistingWorkPolicy.REPLACE, work)
}

private fun disableLocal(context: Context, pendingRemoval: String?) {
    synchronized(notificationLock) {
        val registered = preferences(context).contains(ENABLED)
        preferences(context).edit().clear().putString(REMOVE, pendingRemoval).apply()
        if (pendingRemoval == null) clearGoogleNotifications(context)
        runCatching { NotificationManagerCompat.from(context).cancel(NOTIFICATION) }
        if (BuildConfig.GOOGLE_PUSH && (registered || pendingRemoval != null)) runCatching {
            val fcm = FirebaseMessaging.getInstance()
            fcm.isAutoInitEnabled = false
            fcm.deleteToken()
        }
    }
}

internal fun clearGooglePush(context: Context) {
    disableLocal(context, null)
}

// Serialize the foreground action and refresh worker. No bearer or FCM token is put in WorkManager.
internal suspend fun setGooglePush(context: Context, api: MonitorApi, token: String, enable: Boolean) =
    withContext(Dispatchers.IO) {
        val binding = googlePushBinding(token)
        if (!enable) {
            synchronized(notificationLock) {
                check(DeviceStore(context).googleAccess() == token)
                disableLocal(context, binding)
            }
            syncGooglePush(context)
        }
        registrationLock.withLock {
            check(DeviceStore(context).googleAccess() == token)
            if (enable) {
                check(googlePushAllowed(context))
                NotificationManagerCompat.from(context).createNotificationChannel(
                    NotificationChannel(CHANNEL, "VM incidents", NotificationManager.IMPORTANCE_DEFAULT)
                )
                val fcm = FirebaseMessaging.getInstance()
                try {
                    val registration = checkNotNull(withTimeoutOrNull(20_000) { fcm.token.await() })
                    api.setPush(token, registration)
                    synchronized(notificationLock) {
                        check(DeviceStore(context).googleAccess() == token)
                        preferences(context).edit().clear().putString(ENABLED, binding).apply()
                        fcm.isAutoInitEnabled = true
                    }
                } catch (e: Exception) {
                    // A timed-out POST may have reached the server. Undo it even on navigation.
                    synchronized(notificationLock) {
                        if (DeviceStore(context).googleAccess() == token) {
                            disableLocal(context, binding)
                            syncGooglePush(context)
                        }
                    }
                    throw e
                }
            } else {
                removeRegistration(context, api, token, binding)
            }
        }
    }

private suspend fun removeRegistration(context: Context, api: MonitorApi, token: String, binding: String) {
    val prefs = preferences(context)
    if (prefs.getString(REMOVE, null) == binding) {
        api.setPush(token, null)
        synchronized(notificationLock) {
            if (prefs.getString(REMOVE, null) == binding) prefs.edit().remove(REMOVE).apply()
        }
    }
}

class GooglePushWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (!BuildConfig.GOOGLE_PUSH) return@withContext Result.success()
        try {
            registrationLock.withLock {
                val app = applicationContext
                val token = DeviceStore(app).googleAccess() ?: return@withLock
                val binding = googlePushBinding(token)
                if (googlePushEnabled(app, binding)) {
                    if (!googlePushAllowed(app)) return@withLock
                    // Read the latest value even if multiple rotation callbacks were coalesced.
                    val current = checkNotNull(withTimeoutOrNull(20_000) {
                        FirebaseMessaging.getInstance().token.await()
                    })
                    if (googlePushEnabled(app, binding)) MonitorApi(app).setPush(token, current)
                } else {
                    removeRegistration(app, MonitorApi(app), token, binding)
                }
            }
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if ((e is Rejected && e.status in listOf(401, 403)) || runAttemptCount >= 5)
                Result.failure() else Result.retry()
        }
    }
}

internal fun googlePushNotification(
    context: Context, data: Map<String, String>, binding: String
): Notification? {
    if (data["binding"] != binding || !googlePushEnabled(context, binding) ||
        !googlePushAllowed(context)) return null
    val text = when (data["kind"]) {
        "opened" -> "An incident opened. Check My VMs for details."
        "resolved" -> "An incident resolved. Check My VMs for details."
        else -> return null
    }
    val intent = Intent().setClassName(context, LINKED_MACHINES)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    val open = PendingIntent.getActivity(context, NOTIFICATION, intent, PendingIntent.FLAG_IMMUTABLE)
    return NotificationCompat.Builder(context, CHANNEL)
        .setSmallIcon(R.drawable.ic_phone_alert)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setContentTitle("RDPMonitor").setContentText(text)
        .setContentIntent(open).setAutoCancel(true).build()
}

// Serialize posting and receipt storage with logout, including a late FCM callback.
internal fun receiveGooglePush(
    context: Context, data: Map<String, String>, binding: String, post: (Notification) -> Unit
) {
    synchronized(notificationLock) {
        val notification = googlePushNotification(context, data, binding) ?: return
        try {
            post(notification)
        } catch (_: SecurityException) {
            // Permission may have been revoked after checking it.
            return
        }
        recordGoogleNotification(context, binding, data["kind"], System.currentTimeMillis() / 1000L)
    }
}

class GooglePushService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        if (preferences(this).contains(ENABLED)) syncGooglePush(this)
    }

    @SuppressLint("MissingPermission") // googlePushAllowed checks the system grant, app and channel.
    override fun onMessageReceived(message: RemoteMessage) {
        val token = DeviceStore(this).googleAccess() ?: return
        receiveGooglePush(this, message.data, googlePushBinding(token)) { notification ->
            NotificationManagerCompat.from(this).notify(NOTIFICATION, notification)
        }
    }
}
