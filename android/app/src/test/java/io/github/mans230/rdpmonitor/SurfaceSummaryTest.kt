package io.github.mans230.rdpmonitor

import android.app.PendingIntent
import android.content.Context
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import io.github.mans230.rdpmonitor.core.model.DiskRow
import io.github.mans230.rdpmonitor.core.model.ServerProfile
import io.github.mans230.rdpmonitor.core.model.Snapshot
import io.github.mans230.rdpmonitor.core.storage.DeviceStore
import io.github.mans230.rdpmonitor.surface.STALE_AFTER_MILLIS
import io.github.mans230.rdpmonitor.surface.SurfaceCache
import io.github.mans230.rdpmonitor.surface.SurfaceLaunch
import io.github.mans230.rdpmonitor.surface.surfaceSummary
import io.github.mans230.rdpmonitor.surface.widgetViews
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SurfaceSummaryTest {
    private val profile = ServerProfile("one", "Office", "https://office.example")
    private val sample = Snapshot("host", 12.5, null, null, null, null, null, null,
        listOf(DiskRow("C", 20.0, null), DiskRow("D", 92.0, null)), emptyList(), emptyList(), 1_000_000L)

    @Test fun cachedMetricsUseUnknownAndWorstDiskWithoutClaimingConnection() {
        val summary = surfaceSummary(profile, sample, sample.capturedAt)
        assertEquals("Office", summary.server)
        assertEquals("CPU 13% · RAM — · Disk 92%", summary.metrics)
        assertEquals("Cached · connection unknown", summary.status)
        assertTrue(summary.lastReading.startsWith("Last reading:"))
        assertFalse(summary.setup)
        assertTrue(surfaceSummary(profile, sample.copy(cpu = Double.NaN, disks = emptyList()), sample.capturedAt).metrics.contains("CPU —"))
    }

    @Test fun staleAndFutureTimestampsNeverAppearFresh() {
        assertTrue(surfaceSummary(profile, sample, sample.capturedAt + STALE_AFTER_MILLIS).status.startsWith("Stale"))
        assertTrue(surfaceSummary(profile, sample, sample.capturedAt - 1).status.startsWith("Stale"))
    }

    @Test fun missingSelectionOrSnapshotRequiresSetup() {
        assertTrue(surfaceSummary(null, sample, 0).setup)
        assertTrue(surfaceSummary(profile, null, 0).setup)
    }

    @Test fun widgetRebindsCachedReadingAndSetupState() {
        val context = RuntimeEnvironment.getApplication()
        val launch = PendingIntent.getActivity(context, 0, SurfaceLaunch.intent(context), PendingIntent.FLAG_IMMUTABLE)
        val parent = FrameLayout(context)
        val initial = surfaceSummary(profile, sample, sample.capturedAt)
        val view = widgetViews(context, initial, launch).apply(context, parent)
        assertEquals(initial.metrics, view.findViewById<TextView>(R.id.widget_metrics).text.toString())
        assertEquals(View.GONE, view.findViewById<View>(R.id.widget_setup).visibility)
        val setup = surfaceSummary(null, null, 0)
        widgetViews(context, setup, launch).reapply(context, view)
        assertEquals(setup.server, view.findViewById<TextView>(R.id.widget_server).text.toString())
        assertEquals(View.VISIBLE, view.findViewById<View>(R.id.widget_setup).visibility)
    }

    @Test fun selectionWithoutEncryptedReadingAndLaunchContainNoSecrets() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("app_identity", Context.MODE_PRIVATE).edit().clear().commit()
        val store = DeviceStore(context)
        assertTrue(store.useLocalOwner())
        store.save(profile)
        SurfaceCache.select(context, profile)
        assertTrue(SurfaceCache.load(context).setup)
        val intent = SurfaceLaunch.intent(context)
        assertNull(intent.extras)
        assertNull(intent.data)
        SurfaceCache.select(context, null)
        assertTrue(SurfaceCache.load(context).setup)
    }
}
