package org.aossie.ogh.testing

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import com.ogh.shared.domain.VideoSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test

/**
 * Verifies portrait lock stays enforced against a system landscape `USER_ROTATION`
 * request and encoded RTMP output remains unchanged and uninterrupted.
 */
class OrientationLockTest {

    @get:Rule
    val session = OghTestRule()
    private val driver get() = session.driver
    private var scenario
        get() = session.scenario
        set(value) {
            session.scenario = value
        }

    @Test
    fun requestedLandscapeDoesNotRotateOrReconnectTheLockedPortraitStream() {
        LocalRtmpSink(streamKey = "orientation").use { sink ->
            driver.seedSettings(VideoSource.BACK_CAMERA, lockOrientation = true)
            driver.seedDestinations(sink)
            scenario = driver.launchMainActivity()
            scenario!!.onActivity { activity ->
                Assume.assumeTrue(
                    "Portrait orientation lock is not enforced on sw600dp+ displays",
                    activity.resources.configuration.smallestScreenWidthDp < 600,
                )
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, activity.requestedOrientation)
                assertEquals(Configuration.ORIENTATION_PORTRAIT, activity.resources.configuration.orientation)
            }

            driver.startStream()
            assertAwait(sink.awaitPublish(60_000)) { "Sink never published: ${sink.snapshot()}" }
            assertAwait(sink.awaitVideoFrames(30, 45_000, requireKeyframe = true)) {
                "Sink missing initial frames: ${sink.snapshot()}"
            }

            val before = sink.snapshot()
            val headerBefore = requireNotNull(before.sequenceHeader) { "Missing AVC header: $before" }
            assertEquals(1280, headerBefore.width)
            assertEquals(720, headerBefore.height)
            assertEquals(0, before.sequenceHeaderChangeCount)
            assertTrue("Expected at least one keyframe before rotation: $before", before.videoFrames.any { it.keyFrame })

            val triggerTimestamp = before.videoFrames.last().timestamp
            driver.requestLandscapeRotation()
            // Require >= 20 post-rotation frames plus >= 1s timestamp progression past any pre-trigger queue.
            val postBaseline = sink.snapshot().videoFrameCount
            var after = sink.snapshot()
            assertAwait(
                awaitUntil(30_000) {
                    after = sink.snapshot()
                    val postFrames = after.videoFrames.filter { it.index >= postBaseline }
                    val advancedMs = (postFrames.lastOrNull()?.timestamp ?: triggerTimestamp) - triggerTimestamp
                    postFrames.size >= 20 && advancedMs >= 1_000L
                },
            ) {
                "Stream stalled after rotation: ${sink.snapshot()}"
            }
            driver.waitUntilIdle()

            scenario!!.onActivity { activity ->
                assertEquals(Configuration.ORIENTATION_PORTRAIT, activity.resources.configuration.orientation)
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, activity.requestedOrientation)
            }

            assertNull(after.lastError)
            assertEquals(1, after.connectionCount)
            assertEquals(1, after.publishCount)
            assertEquals(0, after.sequenceHeaderChangeCount)

            val headerAfter = requireNotNull(after.sequenceHeader) { "Missing AVC header after rotation" }
            assertArrayEquals(headerBefore.sps, headerAfter.sps)
            assertArrayEquals(headerBefore.pps, headerAfter.pps)
            assertEquals(before.metadata?.get("width"), after.metadata?.get("width"))
            assertEquals(before.metadata?.get("height"), after.metadata?.get("height"))

            val postFrames = after.videoFrames.filter { it.index >= postBaseline }
            assertTrue("Expected >= 20 post-rotation frames, got ${postFrames.size}", postFrames.size >= 20)
            assertTrue(postFrames.all { (AvcFrameValidator.nalUnitCount(it.payload) ?: 0) > 0 })

            driver.stopStream()
            assertAwait(sink.awaitDisconnected(15_000)) { "Sink stayed open: ${sink.snapshot()}" }
        }
    }
}
