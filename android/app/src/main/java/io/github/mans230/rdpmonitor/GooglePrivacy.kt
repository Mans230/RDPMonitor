package io.github.mans230.rdpmonitor

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.mans230.rdpmonitor.core.storage.DeviceStore
import io.github.mans230.rdpmonitor.ui.theme.Ground
import io.github.mans230.rdpmonitor.ui.theme.Muted
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Device policy has its own preference. The grant belongs only to one in-memory session.
private const val LOCK = "require_device_auth"
private fun privacy(context: Context) =
    context.getSharedPreferences("google_privacy", Context.MODE_PRIVATE)

internal fun googlePrivacyLocked(context: Context) =
    runCatching { privacy(context).getBoolean(LOCK, false) }.getOrDefault(true)

@Composable
private fun rememberGoogleLock(): Boolean {
    val context = LocalContext.current.applicationContext
    var required by remember(context) { mutableStateOf(googlePrivacyLocked(context)) }
    DisposableEffect(context) {
        val prefs = privacy(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            required = googlePrivacyLocked(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        required = googlePrivacyLocked(context)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return required
}

private fun changeGoogleLock(context: Context, token: String, enable: Boolean): Boolean =
    synchronized(DeviceStore.googleDataLock) {
        if (token.isBlank() || DeviceStore(context).googleAccess() != token) return false
        if (enable) updateGoogleWidget(context, null)
        val saved = privacy(context).edit().putBoolean(LOCK, enable).commit()
        if (saved && !enable) updateGoogleWidget(context, readGoogleWidgetSnapshot(context))
        saved
    }

@Composable
internal fun GooglePrivacySettings(token: String) {
    val app = LocalContext.current.applicationContext
    val enabled = rememberGoogleLock()
    val scope = rememberCoroutineScope()
    var error by remember(token) { mutableStateOf<String?>(null) }
    var busy by remember(token) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("App lock", style = MaterialTheme.typography.titleMedium)
        Text(if (enabled) "Unlock when returning to the app. Home screen readings are hidden."
            else "Require your device unlock when returning. This setting stays on after sign-out.",
            color = Muted)
        OutlinedButton(enabled = !busy, onClick = {
            if (!enabled && app.getSystemService(KeyguardManager::class.java)?.isDeviceSecure != true) {
                error = "Set a PIN, pattern or password in Android settings first."
            } else {
                busy = true
                error = null
                scope.launch {
                    val saved = withContext(Dispatchers.IO) {
                        runCatching { changeGoogleLock(app, token, !enabled) }.getOrDefault(false)
                    }
                    if (!saved) error = "Couldn’t save app lock. Try again."
                    busy = false
                }
            }
        }) { Text(if (enabled) "Turn off app lock" else "Turn on app lock") }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Text("Offline snapshots", style = MaterialTheme.typography.titleMedium)
        Text("RDPMonitor saves encrypted server counts and peak usage for 24 hours. Sign out to clear them.",
            color = Muted)
        if (!enabled) Text("Add RDPMonitor · Fleet from your home screen to see dated counts. Open Activity to refresh.",
            color = Muted)
    }
}

@RequiresApi(30)
private fun promptGoogleUnlock(activity: Activity, signal: CancellationSignal, result: (Boolean) -> Unit) {
    if (activity.checkSelfPermission(Manifest.permission.USE_BIOMETRIC) != PackageManager.PERMISSION_GRANTED) {
        result(false)
        return
    }
    BiometricPrompt.Builder(activity)
        .setTitle("Unlock RDPMonitor")
        .setAllowedAuthenticators(Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL)
        .build().authenticate(signal, activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(auth: BiometricPrompt.AuthenticationResult) = result(true)
            override fun onAuthenticationError(code: Int, message: CharSequence) = result(false)
        })
}

// A legacy confirmation activity may report success just before ON_RESUME. A biometric prompt
// must complete while resumed. No previously visible session remains authorized after a pause.
internal class GooglePrivacyGrant {
    var resumed by mutableStateOf(false)
        private set
    private var verified by mutableStateOf(false)
    val visible get() = resumed && verified

    fun resume(deviceUnlocked: Boolean) {
        resumed = true
        if (!deviceUnlocked) verified = false
    }

    fun pause() {
        resumed = false
        verified = false
    }

    fun complete(success: Boolean, legacyCredential: Boolean): Boolean {
        verified = success && (resumed || legacyCredential)
        return verified
    }
}

/** Wrap all signed-in routes, including deep links, dialogs and offline views. Never save a grant. */
@Composable
internal fun GooglePrivacyGate(token: String, signOut: () -> Unit, content: @Composable () -> Unit) {
    if (token.isBlank()) {
        LaunchedEffect(Unit) { signOut() }
        return
    }
    val required = rememberGoogleLock()
    key(token, required) {
        if (required) LockedGoogleSession(signOut, content)
        else content()
    }
}

@Suppress("DEPRECATION") // Android 8–10 support system credentials via the confirmation activity.
@Composable
private fun LockedGoogleSession(signOut: () -> Unit, content: @Composable () -> Unit) {
    val activity = LocalActivity.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val keyguard = activity?.getSystemService(KeyguardManager::class.java)
    val grant = remember(activity, lifecycle) { GooglePrivacyGrant() }
    var attempt by remember { mutableStateOf<CancellationSignal?>(null) }
    var failed by remember { mutableStateOf(false) }

    fun cancel() {
        val current = attempt
        attempt = null
        current?.cancel()
    }
    DisposableEffect(activity, lifecycle) {
        val window = activity?.window
        val secure = WindowManager.LayoutParams.FLAG_SECURE
        val added = window != null && (window.attributes.flags and secure) == 0
        if (added) window?.addFlags(secure)
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> grant.resume(keyguard?.isDeviceLocked == false)
                Lifecycle.Event.ON_PAUSE -> {
                    grant.pause()
                    // On older devices the system credential activity itself pauses us.
                    if (Build.VERSION.SDK_INT >= 30) cancel()
                }
                Lifecycle.Event.ON_STOP -> grant.pause()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            cancel()
            lifecycle.removeObserver(observer)
            if (added) window?.clearFlags(secure)
        }
    }

    val credential = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        // Credential results may arrive before ON_RESUME. Ignore results restored after recreation.
        if (attempt != null && Build.VERSION.SDK_INT < 30) {
            attempt = null
            failed = !grant.complete(it.resultCode == Activity.RESULT_OK && keyguard?.isDeviceSecure == true,
                legacyCredential = true)
        }
    }
    if (grant.visible) {
        content()
        return
    }

    Surface(Modifier.fillMaxSize(), color = Ground) {
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("RDPMonitor is locked", style = MaterialTheme.typography.headlineSmall)
                if (keyguard == null || !keyguard.isDeviceSecure) {
                    Text("Set a device screen lock in Android settings to continue.", color = Muted)
                } else if (activity != null) {
                    Button(enabled = grant.resumed && attempt == null, onClick = {
                        val signal = CancellationSignal()
                        attempt = signal
                        failed = false
                        runCatching {
                            if (Build.VERSION.SDK_INT >= 30) {
                                promptGoogleUnlock(activity, signal) { success ->
                                    if (attempt === signal) {
                                        attempt = null
                                        failed = !grant.complete(success && !keyguard.isDeviceLocked,
                                            legacyCredential = false)
                                    }
                                }
                            } else {
                                credential.launch(requireNotNull(keyguard.createConfirmDeviceCredentialIntent(
                                    "Unlock RDPMonitor", null)))
                            }
                        }.onFailure { cancel(); failed = true }
                    }) { Text("Unlock") }
                }
                if (failed) Text("Couldn’t unlock. Try again.", color = Muted)
                TextButton(onClick = { cancel(); signOut() }) { Text("Sign out") }
            }
        }
    }
}
