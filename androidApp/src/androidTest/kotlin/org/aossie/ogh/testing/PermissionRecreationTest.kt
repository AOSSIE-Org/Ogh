package org.aossie.ogh.testing

import com.ogh.shared.domain.VideoSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Regression cover for Activity recreation across active permission-prompt and
 * post-session lifecycle states.
 */
class PermissionRecreationTest {

    @get:Rule
    val session = OghTestRule()
    private val driver get() = session.driver
    private var scenario
        get() = session.scenario
        set(value) {
            session.scenario = value
        }

    @Test
    fun recreationWhileScreenConsentDialogIsOpenDoesNotAutoStartStreaming() {
        LocalRtmpSink(streamKey = "recreation-consent").use { sink ->
            driver.seedSettings(VideoSource.SCREEN)
            driver.seedDestinations(sink)
            scenario = driver.launchMainActivity()
            assertTrue(driver.waitForText("Go Live", 30_000))

            // Start Screen preparation so MainActivity launches the OS MediaProjection dialog.
            driver.openScreenConsentDialog()

            // Schedules recreation while paused under the OS dialog (recreate() itself requires RESUMED).
            scenario!!.onActivity { it.recreate() }
            driver.clickText("Cancel", 15_000, ignoreCase = true)

            assertTrue(driver.waitForText("Go Live", 30_000))
            assertIdleWithoutAutoStart(sink, expectedConnections = 0, expectedPublishes = 0)
        }
    }

    @Test
    fun recreationAfterCameraSessionStopsDoesNotAutoStartStreaming() {
        LocalRtmpSink(streamKey = "recreation").use { sink ->
            driver.seedSettings(VideoSource.BACK_CAMERA)
            driver.seedDestinations(sink)
            scenario = driver.launchMainActivity()

            // Complete one live session so ViewModel, bound preview, and permissions are populated.
            driver.startStream()
            assertAwait(sink.awaitPublish(60_000)) { "First Go Live failed: ${sink.snapshot()}" }
            assertAwait(sink.awaitVideoFrames(10, 45_000)) { "No video on first session: ${sink.snapshot()}" }
            driver.stopStream()
            assertAwait(sink.awaitDisconnected(15_000)) { "Sink stayed open: ${sink.snapshot()}" }
            val firstSessionFrames = sink.snapshot().videoFrameCount
            driver.waitUntilIdle()

            scenario!!.recreate()
            assertIdleWithoutAutoStart(sink, expectedConnections = 1, expectedPublishes = 1)

            // A subsequent explicit Go Live after recreation must still click, publish, and encode video.
            driver.startStream(requireClick = true)
            assertAwait(sink.awaitPublish(timeoutMs = 60_000, count = 2)) {
                "Second Go Live after recreation failed: ${sink.snapshot()}"
            }
            assertAwait(
                sink.awaitVideoFrames(
                    firstSessionFrames + 10,
                    45_000,
                    requireKeyframe = true,
                    fromIndex = firstSessionFrames,
                ),
            ) {
                "Second Go Live produced no new video: ${sink.snapshot()}"
            }
            val secondSnap = sink.snapshot()
            val secondSessionFrames = secondSnap.videoFrames.filter { it.index >= firstSessionFrames }
            assertTrue("Expected >= 10 frames after recreation: $secondSnap", secondSessionFrames.size >= 10)
            assertTrue("Expected keyframe after recreation: $secondSnap", secondSessionFrames.any { it.keyFrame })
            assertTrue(secondSessionFrames.all { (AvcFrameValidator.nalUnitCount(it.payload) ?: 0) > 0 })
            driver.stopStream()
            assertAwait(sink.awaitDisconnected(15_000)) { "Sink stayed open: ${sink.snapshot()}" }
        }
    }

    private fun assertIdleWithoutAutoStart(
        sink: LocalRtmpSink,
        expectedConnections: Int,
        expectedPublishes: Int,
    ) {
        assertTrue(driver.waitForText("Go Live", 30_000))
        driver.waitUntilIdle()

        assertFalse(driver.hasText("Preparing…"))
        assertFalse(driver.hasText("Stop"))
        assertFalse(driver.isServiceStreaming())
        assertAwait(!sink.awaitConnectionCount(expectedConnections + 1, timeoutMs = 1_500)) {
            "Unexpected RTMP connection after recreate: ${sink.snapshot()}"
        }

        val snap = sink.snapshot()
        assertEquals(expectedConnections, snap.connectionCount)
        assertEquals(expectedPublishes, snap.publishCount)
        assertNull(snap.lastError)
        assertTrue(driver.hasText("Go Live"))
    }
}
