package io.github.mans230.rdpmonitor.surface

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class ServerTileService : TileService() {
    private var listeningScope: CoroutineScope? = null

    override fun onStartListening() {
        super.onStartListening()
        listeningScope?.cancel()
        val scope = CoroutineScope(Job() + Dispatchers.Main.immediate)
        listeningScope = scope
        scope.launch {
            val summary = SurfaceCache.load(applicationContext)
            val tile = qsTile ?: return@launch
            val title = if (summary.setup) {
                listOf("Setup required", summary.server).filter { it.isNotBlank() }.joinToString(" · ")
            } else {
                summary.server
            }
            val details = listOf(summary.metrics, summary.status, summary.lastReading)
                .filter { it.isNotBlank() }
                .joinToString(" · ")
            tile.state = if (summary.setup) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.label = title
                tile.subtitle = details
            } else {
                tile.label = listOf(title, details).filter { it.isNotBlank() }.joinToString(" · ")
            }
            tile.updateTile()
        }
    }

    override fun onStopListening() {
        listeningScope?.cancel()
        listeningScope = null
        super.onStopListening()
    }

    override fun onDestroy() {
        listeningScope?.cancel()
        listeningScope = null
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) {
            unlockAndRun { openApp() }
        } else {
            openApp()
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("StartActivityAndCollapseDeprecated") // Intent overload is required before API 34.
    private fun openApp() {
        val intent = SurfaceLaunch.intent(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            startActivityAndCollapse(intent)
        }
    }
}
