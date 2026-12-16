package org.aossie.ogh.testing

import com.ogh.shared.domain.VideoSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Verifies single-encoder H.264 fan-out to two local RTMP destinations and clean Stop teardown. */
class MultiDestinationFanOutTest {

    @get:Rule
    val session = OghTestRule()
    private val driver get() = session.driver
    private var scenario
        get() = session.scenario
        set(value) {
            session.scenario = value
        }

    @Test
    fun identicalValidAvcFramesArriveAtBothDestinations() {
        LocalRtmpSink(streamKey = "fanout-a").use { sinkA ->
            LocalRtmpSink(streamKey = "fanout-b").use { sinkB ->
                driver.seedSettings(VideoSource.BACK_CAMERA)
                driver.seedDestinations(sinkA, sinkB)
                scenario = driver.launchMainActivity()
                driver.startStream()

                assertAwait(sinkA.awaitPublish(60_000)) { "Sink A never published: ${sinkA.snapshot()}" }
                assertAwait(sinkB.awaitPublish(60_000)) { "Sink B never published: ${sinkB.snapshot()}" }

                // Wait until both sinks overlap on >= 20 valid frames and each has observed a keyframe.
                var a = sinkA.snapshot()
                var b = sinkB.snapshot()
                assertAwait(
                    awaitUntil(45_000) {
                        a = sinkA.snapshot()
                        b = sinkB.snapshot()
                        a.videoFrames.size >= 30 &&
                            b.videoFrames.size >= 30 &&
                            a.videoFrames.any(LocalRtmpSink.VideoFrame::keyFrame) &&
                            b.videoFrames.any(LocalRtmpSink.VideoFrame::keyFrame) &&
                            countMatchingValidFrames(a.videoFrames, b.videoFrames) >= 20
                    },
                ) {
                    "Expected >= 20 matching valid AVC frames across sinks: A=${sinkA.snapshot()} B=${sinkB.snapshot()}"
                }

                assertNull("Sink A error: ${a.lastError}", a.lastError)
                assertNull("Sink B error: ${b.lastError}", b.lastError)
                assertEquals(listOf("fanout-a"), a.publishedStreamNames)
                assertEquals(listOf("fanout-b"), b.publishedStreamNames)

                val headerA = requireNotNull(a.sequenceHeader) { "Missing AVC header on A: $a" }
                val headerB = requireNotNull(b.sequenceHeader) { "Missing AVC header on B: $b" }
                assertEquals(1280, headerA.width)
                assertEquals(720, headerA.height)
                assertTrue(a.sequenceHeaderPayload!!.contentEquals(b.sequenceHeaderPayload!!))
                assertEquals(headerA.width, headerB.width)
                assertEquals(headerA.height, headerB.height)

                listOf(a, b).forEach { snap ->
                    val meta = requireNotNull(snap.metadata) { "Missing onMetaData: $snap" }
                    assertEquals(1280.0, meta["width"] as? Double ?: -1.0, 0.0)
                    assertEquals(720.0, meta["height"] as? Double ?: -1.0, 0.0)
                    assertEquals(7.0, meta["videocodecid"] as? Double ?: -1.0, 0.0)
                    assertTrue("Expected at least one keyframe: $snap", snap.videoFrames.any { it.keyFrame })
                    assertTrue(snap.videoFrames.all { (AvcFrameValidator.nalUnitCount(it.payload) ?: 0) > 0 })
                }

                val matched = countMatchingValidFrames(a.videoFrames, b.videoFrames)
                assertTrue("Expected >= 20 identical valid frames, got $matched", matched >= 20)

                driver.stopStream()
                assertAwait(sinkA.awaitDisconnected(15_000)) { "Sink A stayed open: ${sinkA.snapshot()}" }
                assertAwait(sinkB.awaitDisconnected(15_000)) { "Sink B stayed open: ${sinkB.snapshot()}" }
                driver.waitUntilIdle()

                assertFalse(driver.isServiceStreaming())
                assertFalse(driver.hasText("Stop"))
                assertTrue(driver.waitForText("Settings", 10_000))

                val stoppedA = sinkA.snapshot()
                val stoppedB = sinkB.snapshot()
                assertEquals(0, stoppedA.activeConnectionCount)
                assertEquals(0, stoppedB.activeConnectionCount)
                assertEquals(1, stoppedA.connectionCount)
                assertEquals(1, stoppedB.connectionCount)
                assertEquals(1, stoppedA.publishCount)
                assertEquals(1, stoppedB.publishCount)
                assertNull(stoppedA.lastError)
                assertNull(stoppedB.lastError)
            }
        }
    }

    private fun countMatchingValidFrames(
        first: List<LocalRtmpSink.VideoFrame>,
        second: List<LocalRtmpSink.VideoFrame>,
    ): Int {
        val remaining = second
            .filter { (AvcFrameValidator.nalUnitCount(it.payload) ?: 0) > 0 }
            .groupByTo(mutableMapOf(), LocalRtmpSink.VideoFrame::timestamp)
            .mapValues { (_, list) -> list.toMutableList() }
        return first.count { frame ->
            if ((AvcFrameValidator.nalUnitCount(frame.payload) ?: 0) <= 0) return@count false
            val candidates = remaining[frame.timestamp] ?: return@count false
            val idx = candidates.indexOfFirst {
                it.keyFrame == frame.keyFrame && it.payload.contentEquals(frame.payload)
            }
            if (idx >= 0) {
                candidates.removeAt(idx)
                true
            } else {
                false
            }
        }
    }
}
