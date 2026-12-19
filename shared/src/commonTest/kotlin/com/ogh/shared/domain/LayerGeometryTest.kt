package com.ogh.shared.domain

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LayerGeometryTest {

    // A 16:9 canvas, so rotation in pixels differs from rotation in fractions.
    private val width = 1600f
    private val height = 900f
    private val frame = LayerFrame(0.25f, 0.25f, 0.5f, 0.5f)

    @Test
    fun normalizeAndSnapRotation() {
        assertEquals(0f, LayerGeometry.normalizeRotation(360f))
        assertEquals(270f, LayerGeometry.normalizeRotation(-90f))
        assertEquals(30f, LayerGeometry.normalizeRotation(750f))
        assertEquals(90f, LayerGeometry.snapRotation(87f))
        assertEquals(0f, LayerGeometry.snapRotation(357f))
        assertEquals(45f, LayerGeometry.snapRotation(48f))
        assertEquals(30f, LayerGeometry.snapRotation(30f))
    }

    @Test
    fun clamp_keepsTheFrameInsideTheCanvasAndAboveTheMinimumSize() {
        assertFrame(LayerFrame(0.6f, 0f, 0.4f, 0.2f), LayerGeometry.clamp(LayerFrame(0.9f, -0.1f, 0.4f, 0.2f)))
        assertFrame(LayerFrame(0f, 0f, 1f, LayerGeometry.MIN_SIZE), LayerGeometry.clamp(LayerFrame(-1f, 0f, 3f, 0f)))
        assertTrue(LayerGeometry.clamp(LayerFrame(2f, 2f, 0.3f, 0.3f)).isValid)
    }

    @Test
    fun moved_stopsAtTheCanvasEdges() {
        assertFrame(LayerFrame(0.35f, 0.2f, 0.5f, 0.5f), LayerGeometry.moved(frame, 0.1f, -0.05f))
        assertFrame(LayerFrame(0.5f, 0f, 0.5f, 0.5f), LayerGeometry.moved(frame, 1f, -1f))
    }

    @Test
    fun scaled_growsAroundTheCenterWithinTheCanvas() {
        assertFrame(LayerFrame(0.2f, 0.2f, 0.6f, 0.6f), LayerGeometry.scaled(frame, 1.2f))
        assertFrame(LayerFrame(0f, 0f, 1f, 1f), LayerGeometry.scaled(frame, 10f))
        val smallest = LayerGeometry.scaled(frame, 0f)
        assertEquals(LayerGeometry.MIN_SIZE, smallest.width, 0.0001f)
        assertEquals(0.5f, smallest.x + smallest.width / 2f, 0.0001f)
    }

    @Test
    fun resizedFromCorner_keepsTheOppositeCornerFixed() {
        // Unrotated: dragging the bottom-right corner to (1200, 720).
        val resized = LayerGeometry.resizedFromCorner(
            frame, 0f, LayerCorner.BOTTOM_RIGHT, CanvasPoint(1200f, 720f), width, height,
        )
        assertFrame(LayerFrame(0.25f, 0.25f, 0.5f, 0.55f), resized)

        // Rotated 30°: the top-left corner stays where it was on the canvas.
        val anchor = LayerGeometry.cornerPosition(frame, 30f, LayerCorner.TOP_LEFT, width, height)
        val pointer = CanvasPoint(900f, 800f)
        val rotated = LayerGeometry.resizedFromCorner(frame, 30f, LayerCorner.BOTTOM_RIGHT, pointer, width, height)
        val anchorAfter = LayerGeometry.cornerPosition(rotated, 30f, LayerCorner.TOP_LEFT, width, height)
        assertEquals(anchor.x, anchorAfter.x, 0.5f)
        assertEquals(anchor.y, anchorAfter.y, 0.5f)
        val dragged = LayerGeometry.cornerPosition(rotated, 30f, LayerCorner.BOTTOM_RIGHT, width, height)
        assertEquals(pointer.x, dragged.x, 0.5f)
        assertEquals(pointer.y, dragged.y, 0.5f)
    }

    @Test
    fun resizedFromCorner_neverFlipsOrShrinksBelowTheMinimum() {
        // Dragging the bottom-right corner past the top-left one.
        val resized = LayerGeometry.resizedFromCorner(
            frame, 0f, LayerCorner.BOTTOM_RIGHT, CanvasPoint(0f, 0f), width, height,
        )
        assertEquals(LayerGeometry.MIN_SIZE, resized.width, 0.0001f)
        assertEquals(LayerGeometry.MIN_SIZE, resized.height, 0.0001f)
        assertEquals(0.25f, resized.x, 0.0001f)
        assertTrue(resized.isValid)
    }

    @Test
    fun rotationTowards_measuresClockwiseFromUpAndSnaps() {
        val center = LayerGeometry.center(frame, width, height)
        assertEquals(90f, LayerGeometry.rotationTowards(frame, 0f, CanvasPoint(center.x + 100f, center.y), width, height))
        assertEquals(180f, LayerGeometry.rotationTowards(frame, 0f, CanvasPoint(center.x, center.y + 50f), width, height))
        assertEquals(90f, LayerGeometry.rotationTowards(frame, 0f, CanvasPoint(center.x + 100f, center.y - 5f), width, height))
        assertEquals(12f, LayerGeometry.rotationTowards(frame, 12f, center, width, height))
    }

    @Test
    fun containsAndHitTest_followRotationAndTheTopmostVisibleLayer() {
        val thin = LayerFrame(0.1f, 0.45f, 0.8f, 0.1f)
        val center = LayerGeometry.center(thin, width, height)
        val beside = CanvasPoint(center.x + 600f, center.y)
        val above = CanvasPoint(center.x, center.y - 300f)
        assertTrue(LayerGeometry.contains(thin, 0f, beside, width, height))
        assertFalse(LayerGeometry.contains(thin, 0f, above, width, height))
        assertFalse(LayerGeometry.contains(thin, 90f, beside, width, height))
        assertTrue(LayerGeometry.contains(thin, 90f, above, width, height))

        val bottom = SceneOverlay("bottom", OverlayContent.Text("A", "#FFFFFF"), thin)
        val top = bottom.copy(id = "top", rotationDegrees = 90f)
        val hidden = bottom.copy(id = "hidden", visible = false)
        assertEquals("top", LayerGeometry.hitTest(listOf(bottom, top, hidden), center, width, height)?.id)
        assertEquals("bottom", LayerGeometry.hitTest(listOf(bottom, top), beside, width, height)?.id)
        assertNull(LayerGeometry.hitTest(listOf(hidden), center, width, height))
    }

    @Test
    fun rotationHandle_sitsAboveTheRotatedTopEdge() {
        val center = LayerGeometry.center(frame, width, height)
        val upright = LayerGeometry.rotationHandlePosition(frame, 0f, width, height, 40f)
        assertEquals(center.x, upright.x, 0.01f)
        assertEquals(frame.y * height - 40f, upright.y, 0.01f)
        val turned = LayerGeometry.rotationHandlePosition(frame, 90f, width, height, 40f)
        assertEquals(center.x + frame.height * height / 2f + 40f, turned.x, 0.01f)
        assertEquals(center.y, turned.y, 0.01f)
    }

    @Test
    fun rotationHandle_movesBelowOnlyWhenThereIsNoRoomAbove() {
        assertFalse(LayerGeometry.rotationHandleBelow(frame, 0f, width, height, 40f))

        val atTop = LayerFrame(0.3f, 0f, 0.2f, 0.2f)
        assertTrue(LayerGeometry.rotationHandleBelow(atTop, 0f, width, height, 40f))
        val below = LayerGeometry.rotationHandlePosition(atTop, 0f, width, height, 40f, below = true)
        assertEquals(0.2f * height + 40f, below.y, 0.01f)

        // Full height: neither handle fits, so it stays in its usual place.
        assertFalse(LayerGeometry.rotationHandleBelow(LayerFrame(0f, 0f, 0.5f, 1f), 0f, width, height, 40f))
    }

    private fun assertFrame(expected: LayerFrame, actual: LayerFrame) {
        val close = listOf(
            expected.x to actual.x,
            expected.y to actual.y,
            expected.width to actual.width,
            expected.height to actual.height,
        ).all { (e, a) -> abs(e - a) < 0.0001f }
        assertTrue(close, "expected $expected but was $actual")
    }
}
