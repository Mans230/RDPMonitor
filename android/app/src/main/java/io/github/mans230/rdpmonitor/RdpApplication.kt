package io.github.mans230.rdpmonitor

import android.app.Application
import io.github.mans230.rdpmonitor.alerting.AlertNotifications

/** Creates the four user-visible notification channels once per process, before any service starts. */
class RdpApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AlertNotifications.channels(this)
    }
}
