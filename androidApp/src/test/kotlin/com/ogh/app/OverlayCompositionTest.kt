package org.aossie.ogh

import com.ogh.shared.domain.LayerFrame
import com.ogh.shared.domain.OverlayContent
import com.ogh.shared.domain.OverlayPosition
import com.ogh.shared.domain.SceneOverlay
import com.ogh.shared.domain.SceneTransition
import com.ogh.shared.domain.SceneTransitionType
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class OverlayCompositionTest {

    private val logo = overlay("logo", OverlayContent.Image("content://logo"))
    private val title = overlay("title", OverlayContent.Text("Live", "#FFFFFF"))
    private val badge = overlay("badge", OverlayContent.Text("Guest", "#FACC15"))

    // --- Layout ---

    @Test
    fun fitOverlay_keepsAspectRatioCenteredInsideTheFrame() {
        // A square image in the full frame of a 16:9 canvas is pillarboxed.
        val rect = fitOverlay(LayerFrame(0f, 0f, 1f, 1f), 100, 100, 1280, 720)

        assertClose(PixelRect(left = 280f, top = 0f, width = 720f, height = 720f), rect)
    }

    @Test
    fun fitOverlay_wideContentInASquareFrameIsLetterboxed() {
        val rect = fitOverlay(LayerFrame(0.6f, 0.1f, 0.3f, 0.3f), 400, 100, 1000, 1000)

        assertClose(PixelRect(left = 600f, top = 212.5f, width = 300f, height = 75f), rect)
    }

    @Test
    fun overlayCanvas_isPortraitOnlyForAnUprightCameraPicture() {
        assertEquals(960 to 540, overlayCanvas(960, 540, portraitCameraPicture = false))
        assertEquals(540 to 960, overlayCanvas(960, 540, portraitCameraPicture = true))
    }

    @Test
    fun overlayCanvas_capsTheLongEdgeAndKeepsTheShape() {
        assertEquals(1920 to 1080, overlayCanvas(3840, 2160, portraitCameraPicture = false))
        assertEquals(1080 to 1920, overlayCanvas(3840, 2160, portraitCameraPicture = true))
        assertEquals(1280 to 720, overlayCanvas(1280, 720, portraitCameraPicture = false))
    }

    // --- Planning ---

    @Test
    fun planLayers_keepsVisibleLayersBottomFirstAndReportsUnloadableOnes() {
        val plan = planLayers(
            overlays = listOf(logo, title.copy(visible = false), badge),
            canvasWidth = 1000,
            canvasHeight = 1000,
        ) { overlay -> if (overlay.id == "logo") null else 100 to 50 }

        assertEquals(listOf("badge"), plan.layers.map { it.overlay.id })
        assertEquals(setOf("logo"), plan.unavailable)
    }

    @Test
    fun planLayers_hiddenUnloadableLayersAreNotReported() {
        val plan = planLayers(listOf(logo.copy(visible = false)), 1000, 1000) { null }

        assertTrue(plan.layers.isEmpty())
        assertTrue(plan.unavailable.isEmpty())
    }

    // --- Frame hand-off ---

    @Test
    fun handOff_appliesTheLatestSubmissionInOneFrame() {
        val handOff = FrameContentHandOff<String>()

        handOff.submit("scene A")
        handOff.submit("scene B")

        assertEquals("scene B", handOff.takeForFrame(latchedFrameTimestamp = 1))
        assertNull(handOff.takeForFrame(latchedFrameTimestamp = 2))
        assertEquals("scene B", handOff.current)
    }

    @Test
    fun handOff_gatedContentWaitsForANewSourceFrame() {
        val handOff = FrameContentHandOff<String>()

        handOff.submit("camera layers", gateOnFrameAfter = 500)

        // Only the frame latched before the new source started: keep the cover.
        assertNull(handOff.takeForFrame(latchedFrameTimestamp = 500))
        // The new source delivered a frame: its layers appear on that same frame.
        assertEquals("camera layers", handOff.takeForFrame(latchedFrameTimestamp = 533))
    }

    @Test
    fun handOff_gateNeverOpensWithoutANewFrame() {
        // No timeout may uncover an old frame: however long the new source takes,
        // the previously applied content (the cover) stays.
        val handOff = FrameContentHandOff<String>()
        handOff.submit("cover")
        handOff.takeForFrame(latchedFrameTimestamp = 500)

        handOff.submit("screen layers", gateOnFrameAfter = 500)
        repeat(10_000) { assertNull(handOff.takeForFrame(latchedFrameTimestamp = 500)) }

        assertEquals("cover", handOff.current)
    }

    @Test
    fun handOff_anUngatedSubmissionReplacesAGatedOne() {
        // For example Hide Video during a source switch: the slate must not wait.
        val handOff = FrameContentHandOff<String>()

        handOff.submit("camera layers", gateOnFrameAfter = 500)
        handOff.submit("slate")

        assertEquals("slate", handOff.takeForFrame(latchedFrameTimestamp = 500))
    }

    /** A clock that advances only while [awaitSettled] sleeps, reading [frames] by time. */
    private class FakeSource(private val frames: List<Pair<Long, Long>>) {
        var time = 0L
        val now: () -> Long = { time }
        val sleep: (Long) -> Unit = { time += it }
        val read: () -> Long = { frames.last { (at, _) -> at <= time }.second }
    }

    @Test
    fun awaitSettled_waitsForAFrameThatArrivesAfterTheSourceStopped() {
        // The stopped source's last in-flight frame lands 60 ms later.
        val source = FakeSource(listOf(0L to 100L, 60L to 200L))
        val result = awaitSettled(source.read, quietMs = 150, timeoutMs = 1_000, pollMs = 10, source.now, source.sleep)
        assertEquals(SettledValue(200L, settled = true), result)
        assertTrue(source.time >= 60 + 150)
    }

    @Test
    fun awaitSettled_returnsAfterTheQuietPeriodWhenNothingArrives() {
        val source = FakeSource(listOf(0L to 100L))
        val result = awaitSettled(source.read, quietMs = 150, timeoutMs = 1_000, pollMs = 10, source.now, source.sleep)
        assertEquals(SettledValue(100L, settled = true), result)
        assertEquals(150L, source.time)
    }

    @Test
    fun awaitSettled_givesUpWhenFramesKeepArriving() {
        val source = FakeSource((0L..2_000L step 50).map { it to it })
        val result = awaitSettled(source.read, quietMs = 150, timeoutMs = 1_000, pollMs = 10, source.now, source.sleep)
        assertFalse(result.settled)
        assertEquals(1_000L, source.time)
    }

    @Test
    fun awaitSettled_stopsWhenInterruptedAndKeepsTheInterrupt() {
        val source = FakeSource(listOf(0L to 100L))
        try {
            val result = awaitSettled(source.read, quietMs = 150, timeoutMs = 1_000, pollMs = 10, source.now) {
                throw InterruptedException()
            }
            assertEquals(SettledValue(100L, settled = false), result)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun handOff_awaitAppliedReturnsOnceTheGlThreadDrewTheSubmission() {
        val handOff = FrameContentHandOff<String>()
        val generation = handOff.submit("slate")
        val waiting = CountDownLatch(1)
        var applied = false

        val waiter = thread {
            waiting.countDown()
            applied = handOff.awaitApplied(generation, timeoutMs = 5_000)
        }
        assertTrue(waiting.await(5, TimeUnit.SECONDS))
        // The GL thread draws the next frame.
        thread { handOff.takeForFrame(latchedFrameTimestamp = 1) }.join(5_000)
        waiter.join(5_000)

        assertTrue(applied)
    }

    @Test
    fun handOff_awaitAppliedTimesOutWhenNoFrameIsDrawn() {
        val handOff = FrameContentHandOff<String>()

        assertFalse(handOff.awaitApplied(handOff.submit("slate"), timeoutMs = 50))
    }

    @Test
    fun handOff_aLaterAppliedSubmissionSatisfiesAnEarlierWait() {
        val handOff = FrameContentHandOff<String>()
        val first = handOff.submit("A")
        handOff.submit("B")

        handOff.takeForFrame(latchedFrameTimestamp = 1)

        assertTrue(handOff.awaitApplied(first, timeoutMs = 0))
    }

    @Test
    fun handOff_aTimedOutHideLeavesItsSubmissionUnapplied() {
        // pauseVideo reports failure and restores the layers when no frame drew the slate.
        val handOff = FrameContentHandOff<String>()
        val slate = handOff.submit("slate")

        assertFalse(handOff.awaitApplied(slate, timeoutMs = 20))
        handOff.submit("layers")

        assertEquals("layers", handOff.takeForFrame(latchedFrameTimestamp = 1))
        assertNull(handOff.current?.takeIf { it == "slate" })
    }

    @Test
    fun handOff_anInterruptedWaitReportsNotAppliedAndKeepsTheInterrupt() {
        val handOff = FrameContentHandOff<String>()
        val generation = handOff.submit("cover")
        var applied = true
        var stillInterrupted = false

        val waiter = thread {
            Thread.currentThread().interrupt()
            applied = handOff.awaitApplied(generation, timeoutMs = 5_000)
            stillInterrupted = Thread.currentThread().isInterrupted
        }
        waiter.join(5_000)

        assertFalse(applied)
        assertTrue(stillInterrupted)
    }

    // --- Transitions ---

    private val fade = SceneTransition(SceneTransitionType.FADE, 500)

    @Test
    fun planTransition_cutOrNoTransitionNeverAnimates() {
        assertEquals(TransitionPlan.CUT, planTransition(SceneTransition(), changesSource = true, isStreaming = true, isVideoHidden = false))
        assertEquals(TransitionPlan.CUT, planTransition(null, changesSource = false, isStreaming = true, isVideoHidden = false))
    }

    @Test
    fun planTransition_animatesOnlyAPublishingSessionWithVideoShown() {
        // Before going live the preview switches at once; with the slate shown nothing is visible to fade.
        assertEquals(TransitionPlan.CUT, planTransition(fade, changesSource = false, isStreaming = false, isVideoHidden = false))
        assertEquals(TransitionPlan.CUT, planTransition(fade, changesSource = true, isStreaming = true, isVideoHidden = true))
    }

    @Test
    fun planTransition_crossfadesTheSameSourceAndFadesThroughBlackOnASourceChange() {
        assertEquals(TransitionPlan(500, 0, 0), planTransition(fade, changesSource = false, isStreaming = true, isVideoHidden = false))
        assertEquals(TransitionPlan(0, 250, 250), planTransition(fade, changesSource = true, isStreaming = true, isVideoHidden = false))
        val quick = SceneTransition(SceneTransitionType.FADE, 250)
        assertEquals(TransitionPlan(0, 125, 125), planTransition(quick, changesSource = true, isStreaming = true, isVideoHidden = false))
    }

    /** Runs a phase on a fake clock where drawing a frame takes [drawMs]; returns progress values and end time. */
    private fun runPhase(durationMs: Int, drawMs: Long): Pair<List<Float>, Long> {
        var time = 0L
        val shown = mutableListOf<Float>()
        runTransitionPhase(durationMs, now = { time }, sleep = { time += it }) { progress ->
            shown += progress
            time += drawMs
        }
        return shown to time
    }

    @Test
    fun transitionPhase_lastsItsDurationWhenFramesDrawFast() {
        // A screen source can render at 60 fps or more; the phase must not finish early.
        val (shown, end) = runPhase(durationMs = 1_000, drawMs = 5)
        assertTrue(end in 1_000L..1_000L + TRANSITION_FRAME_MS, "ended at $end")
        assertEquals(31, shown.size)
        assertEquals(0f, shown.first())
        assertTrue(shown.zipWithNext().all { (a, b) -> b > a })
        assertTrue(shown.all { it in 0f..1f })
    }

    @Test
    fun transitionPhase_lastsItsDurationWhenFramesDrawSlowly() {
        val (shown, end) = runPhase(durationMs = 500, drawMs = 120)
        assertTrue(end in 500L..500L + 120, "ended at $end")
        assertEquals(5, shown.size)
    }

    @Test
    fun transitionPhase_showsNothingWithoutDurationAndIsBoundedOnAStalledClock() {
        assertTrue(runPhase(durationMs = 0, drawMs = 5).first.isEmpty())
        var shown = 0
        runTransitionPhase(1_000, now = { 0L }, sleep = {}) { shown++ }
        assertEquals(MAX_TRANSITION_FRAMES, shown)
    }

    @Test
    fun transitionPhase_stopsWhenInterruptedAndKeepsTheInterrupt() {
        var shown = 0
        try {
            runTransitionPhase(1_000, now = { 0L }, sleep = { throw InterruptedException() }) { shown++ }
            assertEquals(1, shown)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun easeInOut_startsAndEndsGentlyWithinRange() {
        assertEquals(0f, easeInOut(0f))
        assertEquals(1f, easeInOut(1f))
        assertEquals(0.5f, easeInOut(0.5f))
        assertTrue(easeInOut(0.1f) < 0.1f && easeInOut(0.9f) > 0.9f)
        assertEquals(1f, easeInOut(2f))
    }

    // --- Revisions ---

    @Test
    fun latestRevision_rejectsAnUpdateOlderThanOneAlreadyApplied() {
        val revisions = LatestRevision()

        assertTrue(revisions.accept(2)) // layers set when the session starts
        assertFalse(revisions.accept(1)) // an earlier queued push arrives late

        assertTrue(revisions.accept(2))
        assertTrue(revisions.accept(3))
    }

    @Test
    fun latestRevision_acceptsUpdatesArrivingInOrder() {
        val revisions = LatestRevision()

        assertTrue((1L..100L).all(revisions::accept))
    }

    // --- Retained images ---

    @Test
    fun retainedImages_holdOnlyTheCurrentCompositionsImagesAcrossRepeatedChanges() {
        var loads = 0
        val images = RetainedImages { uri -> loads++; "bitmap of $uri" }

        repeat(50) { round ->
            val uris = setOf("content://a", "content://img$round")
            images.retainOnly(uris)
            uris.forEach(images::get)
        }

        assertEquals(2, images.size)
        // The image both compositions use is decoded once, not on every change.
        assertEquals(1 + 50, loads)
    }

    @Test
    fun retainedImages_retryAnImageThatCouldNotBeReadUntilItRecovers() {
        var readable = false
        val images = RetainedImages { uri -> if (readable) "bitmap of $uri" else null }

        assertNull(images.get("content://a"))
        readable = true

        assertEquals("bitmap of content://a", images.get("content://a"))
        assertSame(images.get("content://a"), images.get("content://a"))
    }

    @Test
    fun describeOverlays_namesKindsOnly() {
        assertEquals("image, text", describeOverlays(setOf("logo", "title"), listOf(logo, title, badge)))
    }

    private fun overlay(id: String, content: OverlayContent) =
        SceneOverlay(id = id, content = content, frame = OverlayPosition.TOP_RIGHT.frame)

    private fun assertClose(expected: PixelRect, actual: PixelRect) {
        listOf(
            expected.left to actual.left,
            expected.top to actual.top,
            expected.width to actual.width,
            expected.height to actual.height,
        ).forEach { (e, a) -> assertEquals(e, a, 0.001f, "expected $expected but was $actual") }
    }
}
