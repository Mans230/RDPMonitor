package io.github.mans230.rdpmonitor

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.mans230.rdpmonitor.core.model.Snapshot
import io.github.mans230.rdpmonitor.data.SnapshotDecoder
import io.github.mans230.rdpmonitor.ui.StaleReadingBanner
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class StaleReadingStateTest {
    @Test fun onlyAnExplicitBooleanMarksAServerSamplePaused() {
        fun sample(stale: String, age: String) = SnapshotDecoder.decode(
            """{"hostname":"fixture","cpu":{},"ram":{},"ts":1000,"stale":$stale,"sample_age":$age}""")
        assertTrue(sample("true", "30").stale)
        assertEquals(30.0, sample("true", "30").sampleAgeSeconds!!, 0.0)
        assertFalse(sample("\"true\"", "-1").stale)
        assertNull(sample("false", "-1").sampleAgeSeconds)
    }
    private val capturedAt = 1_795_650_000_000L
    private val snapshot = Snapshot(host = "srv", cpu = 12.0, ram = 34.0, ramUsed = 2L, ramTotal = 4L,
        downloadBps = null, uploadBps = null, sessions = 1, disks = emptyList(), processes = emptyList(),
        history = emptyList(), capturedAt = capturedAt)

    @Test fun aCachedReadingIsNamedDisconnectedAndTimestamped() {
        val text = staleReadingNotice(connected = false, fromCache = true, capturedAt = capturedAt)
        assertTrue(text.startsWith("Disconnected"))
        assertTrue(text.contains("cached reading"))
        assertTrue(text.contains("Last reading at ${readingTimestamp(capturedAt)}"))
        assertFalse(text.contains("Connection interrupted"))
    }

    @Test fun aDisconnectedLiveReadingIsNotCalledCached() {
        val text = staleReadingNotice(connected = false, fromCache = false, capturedAt = capturedAt)
        assertFalse(text.contains("cached"))
        assertTrue(text.contains("Last reading at ${readingTimestamp(capturedAt)}"))
    }

    @Test fun anInterruptedLiveSessionHasItsOwnWording() {
        val text = staleReadingNotice(connected = true, fromCache = false, capturedAt = capturedAt)
        assertTrue(text.startsWith("Connection interrupted"))
        assertTrue(text.contains("current reading is stale"))
        assertTrue(text.contains("Last reading at ${readingTimestamp(capturedAt)}"))
    }

    @Test fun endingASessionKeepsTheLastReadingButNeverAsLive() {
        val ended = AppState(snapshot = snapshot, connected = true, snapshotFromCache = false).sessionEnded()
        assertFalse(ended.connected)
        assertTrue(ended.readingsStale)
        assertEquals(snapshot, ended.snapshot)
        assertEquals(AppState(profiles = ended.profiles), ended.disconnected())
        assertFalse(ended.disconnected().snapshotFromCache)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-mdpi")
class StaleReadingBannerTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private val snapshot = Snapshot(host = "srv", cpu = 12.0, ram = 34.0, ramUsed = 2L, ramTotal = 4L,
        downloadBps = null, uploadBps = null, sessions = 1, disks = emptyList(), processes = emptyList(),
        history = emptyList(), capturedAt = 1_795_650_000_000L)

    @Test fun cachedBannerShowsTheTimestampAndOffersRetryAndSignIn() {
        var retries = 0
        var signIns = 0
        ui.setContent {
            RdpTheme {
                StaleReadingBanner(AppState(snapshot = snapshot, connected = false, readingsStale = true,
                    snapshotFromCache = true), onRetry = { retries++ }, onSignIn = { signIns++ })
            }
        }
        ui.onNodeWithText("Last reading at", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Disconnected", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Retry").performClick()
        ui.onNodeWithText("Sign in again").performClick()
        ui.runOnIdle {
            assertEquals(1, retries)
            assertEquals(1, signIns)
        }
    }

    @Test fun interruptedBannerSaysCurrentReadingsAreStaleAndSkipsSignIn() {
        ui.setContent {
            RdpTheme {
                StaleReadingBanner(AppState(snapshot = snapshot, connected = true, readingsStale = true),
                    onRetry = {}, onSignIn = {})
            }
        }
        ui.onNodeWithText("Connection interrupted", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Last reading at", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Sign in again").assertDoesNotExist()
        ui.onNodeWithText("Retry").assertIsDisplayed()
    }

    @Test fun aPausedServerDoesNotPretendTheConnectionWasInterrupted() {
        ui.setContent {
            RdpTheme {
                StaleReadingBanner(AppState(snapshot = snapshot.copy(stale = true, sampleAgeSeconds = 32.0),
                    connected = true, readingsStale = true), onRetry = {}, onSignIn = {})
            }
        }
        ui.onNodeWithText("Server paused", substring = true).assertIsDisplayed()
        ui.onNodeWithText("32 s", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Connection interrupted", substring = true).assertDoesNotExist()
        ui.onNodeWithText("Retry").assertIsDisplayed()
    }
}
