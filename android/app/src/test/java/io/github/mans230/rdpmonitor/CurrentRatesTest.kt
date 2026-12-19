package io.github.mans230.rdpmonitor

import io.github.mans230.rdpmonitor.core.model.*
import org.junit.Assert.*
import org.junit.Test

class CurrentRatesTest {
    private val sample = Snapshot("fixture", null, null, null, null, 999.0, 888.0, null,
        emptyList(), emptyList(), emptyList(), 2000)
    private val interval = NetworkInterval(1000, 2000, 1.0, 100, 50)

    @Test fun modernServerUsesMeasuredIntervalsInsteadOfLegacyRates() {
        val modern = sample.copy(network = NetworkTelemetry(2000, 2000, NetworkStatus.Measured, listOf(interval)))
        assertEquals(TransferRates(100.0, 50.0), modern.currentTransferRates())
        assertEquals(TransferRates(null, null), modern.currentTransferRates(readingsStale = true))
        NetworkStatus.entries.filter { it != NetworkStatus.Measured }.forEach { status ->
            assertEquals("$status must not fall back to old numeric rates", TransferRates(null, null),
                modern.copy(network = modern.network!!.copy(status = status)).currentTransferRates())
        }
    }

    @Test fun oldServersRemainSupportedButPausedAndDisconnectedSamplesNeverClaimLiveRates() {
        assertEquals(TransferRates(999.0, 888.0), sample.currentTransferRates())
        assertEquals(TransferRates(null, null), sample.copy(stale = true).currentTransferRates())
        assertEquals(TransferRates(null, null), sample.currentTransferRates(readingsStale = true))
    }
}
