package io.github.mans230.rdpmonitor

import io.github.mans230.rdpmonitor.feature.more.Feature
import io.github.mans230.rdpmonitor.feature.more.ToolCatalog
import io.github.mans230.rdpmonitor.feature.more.documentless
import io.github.mans230.rdpmonitor.feature.more.requiresAdministration
import org.junit.Assert.*
import org.junit.Test

class ScreenHardeningTest {
    private val report = """
        Immunization test RDP

        [OK] NLA (Network layer authentication): Activated
        [X] Account lock: Disabled — Experimentation has no limits
        [WARN] Account Administrator With its default name — Rename it (If you use it to login!)
        Automatic repair: /harden fix
    """.trimIndent()

    @Test fun hardeningProjectionDistinguishesPassFailWarnFromThePlainTextReport() {
        val checks = hardeningProjection(report)
        assertEquals(listOf(
            HardeningStatus.Pass, HardeningStatus.Fail, HardeningStatus.Warn),
            checks.map { it.status })
        assertEquals(listOf("Network Level Authentication", "Account lockout policy", "Administrator account"),
            checks.map { it.label })
        assertTrue(checks[0].detail.contains("Activated"))
    }

    @Test fun hardeningUnknownFieldsNeverPresentAsSecure() {
        // Report sections missing, malformed or in an unreadable language stay Unknown.
        for (text in listOf("", "?", "NLA|?", "Account lock: I couldn’t read politics", "UNRELATED TEXT ONLY", "NLA: enabled?")) {
            val checks = hardeningProjection(text)
            assertEquals("checks exist", 3, checks.size)
            assertTrue("text=$text unknown present", checks.any { it.status == HardeningStatus.Unknown })
            checks.filter { it.status == HardeningStatus.Unknown }.forEach {
                assertTrue(it.detail.isNotBlank())
            }
        }
        // An explicitly disabled threshold is a fail, not an unknown.
        assertEquals(HardeningStatus.Fail, hardeningProjection("Account lock: Disabled")[1].status)
        // A zero threshold is a fail even when phrased numerically.
        assertEquals(HardeningStatus.Fail, hardeningProjection("Account lock: After 0 Failed attempt")[1].status)
        // A real number passes.
        assertEquals(HardeningStatus.Pass, hardeningProjection("Account lock: After 10 Failed attempt")[1].status)
    }

    @Test fun localizationVariantsStillClassify() {
        // The server report is locale-dependent; accept the known English variants.
        assertEquals(HardeningStatus.Pass, hardeningProjection("NLA: Enabled")[0].status)
        assertEquals(HardeningStatus.Pass, hardeningProjection("NLA: Activated")[0].status)
        assertEquals(HardeningStatus.Fail, hardeningProjection("NLA: 0")[0].status)
        assertEquals(HardeningStatus.Pass, hardeningProjection("NLA: 1")[0].status)
        assertEquals(HardeningStatus.Pass, hardeningProjection("Account Administrator: Renamed or not found")[2].status)
        assertEquals(HardeningStatus.Warn, hardeningProjection("Account Administrator With its default name — Rename it")[2].status)
    }

    @Test fun newFeaturesStayAdminOnlyAndRequestNothingUnderMonitoring() {
        assertTrue(Feature.Screen.requiresAdministration)
        assertTrue(Feature.Hardening.requiresAdministration)
        assertTrue(ToolCatalog.documentsFor(Feature.Screen, administration = false).isEmpty())
        assertTrue(ToolCatalog.documentsFor(Feature.Hardening, administration = false).isEmpty())
        // They are request-driven screens: no document catalog even with administration.
        assertTrue(Feature.Screen.documentless)
        assertTrue(Feature.Hardening.documentless)
        assertEquals(emptyList<Pair<String, String>>(), ToolCatalog.documents(Feature.Screen))
        assertEquals(emptyList<Pair<String, String>>(), ToolCatalog.documents(Feature.Hardening))
        assertEquals(emptyList<Any>(), ToolCatalog.tools(Feature.Screen))
        assertEquals(emptyList<Any>(), ToolCatalog.tools(Feature.Hardening))
    }

    @Test fun screenFailureCarriesDenialSeparately() {
        val denied = ScreenState(failure = "Screen view requires administration access.")
        assertTrue(denied.denied)
        assertFalse(ScreenState(failure = "The screen capture could not be decoded.").denied)
        assertFalse(ScreenState().denied)
    }
}
