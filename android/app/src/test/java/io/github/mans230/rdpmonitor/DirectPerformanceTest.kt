package io.github.mans230.rdpmonitor

import io.github.mans230.rdpmonitor.core.model.NetworkInterval
import io.github.mans230.rdpmonitor.feature.bandwidth.mergeNetworkPoints
import io.github.mans230.rdpmonitor.core.security.phoneFingerprint
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

/** Offline CPU comparisons. These timings do not include Android rendering, hardware keys or network latency. */
class DirectPerformanceTest {
    @Volatile private var sink: Any? = null

    private fun measure(label: String, before: () -> Any, after: () -> Any) {
        assertEquals(before(), after())
        fun batch(block: () -> Any): Long {
            val start = System.nanoTime()
            repeat(300) { sink = block() }
            return (System.nanoTime() - start) / 300
        }
        val a = mutableListOf<Long>()
        val b = mutableListOf<Long>()
        repeat(31) { i ->
            val x: Long
            val y: Long
            if (i % 2 == 0) { x = batch(before); y = batch(after) }
            else { y = batch(after); x = batch(before) }
            if (i >= 10) { a += x; b += y }
        }
        println("CPU_NS $label old=${a.sorted()[10]} new=${b.sorted()[10]} batches=21")
    }

    private fun oldMerge(a: List<NetworkInterval>, b: List<NetworkInterval>, now: Long) =
        (b + a).distinctBy { it.endAt }.sortedBy { it.startAt }
            .filter { it.endAt > now - 300000L && it.endAt <= now }.takeLast(300)

    private fun point(i: Int) = NetworkInterval(i * 1000L, (i + 1) * 1000L, 1.0, i.toLong(), 212L)

    @Test fun timing() {
        val bytes = Random(31).nextBytes(294)
        measure("phone_fingerprint", {
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { b -> "%02x".format(b) }
        }, { phoneFingerprint(bytes) })
        val a = (0..299).map(::point)
        for (size in listOf(1, 300)) {
            val b = (301-size..300).map(::point)
            measure("chart_merge_$size", { oldMerge(a, b, 301000) }, { mergeNetworkPoints(a, b, 301000) })
        }
    }

    @Test fun overlappingAndDisorderedSamplesMatchReference() {
        val rng = Random(91)
        repeat(200) {
            val a = (0..299).map(::point)
            val b = List(rng.nextInt(300)) { point(rng.nextInt(320)).copy(downloadBytes = 9999L) }
            assertEquals(oldMerge(a, b, 301000), mergeNetworkPoints(a, b, 301000))
        }
    }
}
