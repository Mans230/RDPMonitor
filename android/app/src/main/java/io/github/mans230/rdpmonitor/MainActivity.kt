package io.github.mans230.rdpmonitor

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import io.github.mans230.rdpmonitor.alerting.AlertNotifications
import io.github.mans230.rdpmonitor.alerting.PhoneAlerts
import io.github.mans230.rdpmonitor.core.security.PHONE_INVITE_SCHEME
import io.github.mans230.rdpmonitor.ui.AppEntry
import io.github.mans230.rdpmonitor.ui.DirectMonitor
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.lifecycle.compose.LifecycleStartEffect
import io.github.mans230.rdpmonitor.BuildConfig
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
import io.github.mans230.rdpmonitor.ui.components.AppearanceShell

internal const val LINKED_MACHINES = "io.github.mans230.rdpmonitor.LinkedMachines"
internal enum class Source { Direct, Linked, Private }
internal val LocalSwitchSource = staticCompositionLocalOf<(Source) -> Unit> { {} }

class MainActivity: ComponentActivity() {
    private var screen by mutableStateOf(Source.Private)
    private var returnTo by mutableStateOf(Source.Direct)
    private val model: RdpViewModel by viewModels()
    private val overviewLaunch = mutableIntStateOf(0)
    private var pendingAlertProfile: String? = null
    private var pendingAlertIncident: String? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); enableEdgeToEdge()
        if (BuildConfig.GOOGLE_MONITOR && !BuildConfig.DIRECT_PHONE) {
            screen = Source.Linked
            setContent { RdpTheme { AppearanceShell { GoogleMonitor(null) } } }
            return
        }
        val restoredAlert = savedInstanceState?.getString(KEY_ALERT_PROFILE)
        if (restoredAlert != null) {
            pendingAlertProfile = restoredAlert
            pendingAlertIncident = savedInstanceState.getString(KEY_ALERT_INCIDENT)
            overviewLaunch.intValue = (savedInstanceState.getInt(KEY_ALERT_LAUNCH, 0) + 1)
        }
        screen = savedInstanceState?.getString("source")?.let(Source::valueOf)
            ?: if (BuildConfig.DIRECT_PHONE && intent?.action == Intent.ACTION_MAIN &&
                !io.github.mans230.rdpmonitor.core.storage.DeviceStore(this).hasPendingRequest()) Source.Direct else Source.Private
        returnTo = savedInstanceState?.getString("return")?.let(Source::valueOf)
            ?: if (BuildConfig.DIRECT_PHONE) Source.Direct else Source.Private
        setContent { RdpTheme { AppearanceShell {
            val saved = rememberSaveableStateHolder()
            val navigate = remember { { next: Source ->
                if (next == Source.Linked && screen != Source.Linked) returnTo = screen
                if (next == Source.Private && screen == Source.Linked && !model.hasPendingPairing() &&
                    !model.state.value.busy && !model.state.value.actionBusy) {
                    // A relay VM ID is never proof that a saved private session belongs to it.
                    saved.removeState("private")
                    model.appIdentityChanged()
                    pendingAlertProfile = null
                    pendingAlertIncident = null
                    overviewLaunch.intValue = 0
                }
                screen = next
            } }
            CompositionLocalProvider(LocalSwitchSource provides navigate) {
                BackHandler(screen == Source.Linked || (BuildConfig.DIRECT_PHONE && screen == Source.Private)) {
                    screen = if (screen == Source.Linked) returnTo else Source.Direct
                }
                when (screen) {
                    Source.Direct -> DirectMonitor(
                        linked = if (BuildConfig.GOOGLE_MONITOR) ({ navigate(Source.Linked) }) else null,
                        close = { navigate(Source.Private) })
                    Source.Linked -> GoogleMonitor { screen = returnTo }
                    Source.Private -> saved.SaveableStateProvider("private") {
                        LifecycleStartEffect(model) {
                            model.foreground(true)
                            onStopOrDispose { model.foreground(false) }
                        }
                        key(overviewLaunch.intValue) {
                            AppEntry(model, ::openBrowser, openOverview = overviewLaunch.intValue != 0,
                                alertLaunch = overviewLaunch.intValue)
                        }
                    }
                }
            }
        } } }
        if (restoredAlert != null) model.openAlert(restoredAlert, pendingAlertIncident)
        else if (savedInstanceState == null || (screen == Source.Private && model.hasPendingPairing())) intent?.let(::handleLink)
        else intent?.takeIf(::isAlertIntent)?.let(::handleLink)
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleLink(intent) }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("source", screen.name)
        outState.putString("return", returnTo.name)
        pendingAlertProfile?.let {
            outState.putString(KEY_ALERT_PROFILE, it)
            outState.putString(KEY_ALERT_INCIDENT, pendingAlertIncident)
            outState.putInt(KEY_ALERT_LAUNCH, overviewLaunch.intValue)
        }
    }

    private fun isAlertIntent(source: Intent) =
        source.component?.className == AlertNotifications.OVERVIEW && source.action == AlertNotifications.OPEN

    private fun handleLink(source: Intent) {
        if (BuildConfig.GOOGLE_MONITOR && !BuildConfig.DIRECT_PHONE) return
        if (BuildConfig.GOOGLE_MONITOR && source.component?.className == LINKED_MACHINES) {
            if (screen != Source.Linked && source !== intent) returnTo = screen
            screen = Source.Linked
            return
        }
        if (isAlertIntent(source)) {
            setIntent(Intent(this, MainActivity::class.java))
            val profile = PhoneAlerts.notificationTarget(this, source.getStringExtra("profile")) ?: return
            val state = model.state.value
            if (state.busy || state.actionBusy) return
            pendingAlertProfile = profile.id
            screen = Source.Private
            pendingAlertIncident = source.getStringExtra("incident")
            overviewLaunch.intValue++
            model.openAlert(profile.id, pendingAlertIncident)
            return
        }
        if (source.action != Intent.ACTION_VIEW) return
        val link = source.data ?: return
        // Do not retain an invitation or authorization code in the activity's Intent.
        setIntent(Intent(this, MainActivity::class.java))
        if (link.scheme != PHONE_INVITE_SCHEME) return
        if (link.host !in setOf("pair", "auth")) return
        screen = Source.Private
        when (link.host) {
            "pair" -> model.receivePairingLink(link.toString())
            "auth" -> model.callback(link.toString())
        }
    }
    private companion object {
        const val KEY_ALERT_PROFILE = "alert_profile"
        const val KEY_ALERT_INCIDENT = "alert_incident"
        const val KEY_ALERT_LAUNCH = "alert_launch"
    }
    private fun openBrowser(url: String) {
        try { CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(this, url.toUri()) }
        catch (_: android.content.ActivityNotFoundException) {
            android.widget.Toast.makeText(this, "Install a browser to use secure Passkey sign-in.", android.widget.Toast.LENGTH_LONG).show()
        }
    }
}
