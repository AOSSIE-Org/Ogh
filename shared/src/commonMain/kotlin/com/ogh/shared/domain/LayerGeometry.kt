package com.ogh.shared.domain

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** A corner of a layer's frame, before rotation. */
enum class LayerCorner(internal val signX: Int, internal val signY: Int) {
    TOP_LEFT(-1, -1),
    TOP_RIGHT(1, -1),
    BOTTOM_LEFT(-1, 1),
    BOTTOM_RIGHT(1, 1),
}

/** A point on the composition canvas, in pixels. */
data class CanvasPoint(val x: Float, val y: Float)

/**
 * Geometry for editing layers. Frames are stored as fractions of the canvas,
 * but rotation is applied in pixels, so functions that involve rotation take
 * the canvas size. Every frame returned keeps a size of at least
 * [MIN_SIZE] and lies within the canvas before rotation, the rule
 * [LayerFrame.isValid] checks on restore.
 */
object LayerGeometry {
    /** Smallest width or height of a frame, as a fraction of the canvas. */
    const val MIN_SIZE = 0.05f

    /** Rotations within this many degrees of a multiple of 45° snap to it. */
    const val SNAP_DEGREES = 4f

    /** Keyboard nudge, and the larger step used with Shift and by accessibility actions. */
    const val NUDGE_STEP = 0.01f
    const val LARGE_NUDGE_STEP = 0.05f

    /** Scale step for keyboard and accessibility "larger"/"smaller" actions. */
    const val SCALE_STEP = 1.1f

    /** [degrees] brought into 0 (inclusive) to 360 (exclusive). */
    fun normalizeRotation(degrees: Float): Float {
        val wrapped = degrees % 360f
        val positive = if (wrapped < 0f) wrapped + 360f else wrapped
        return if (positive >= 360f) 0f else positive
    }

    /** [degrees], normalized, snapped to a multiple of 45° when within [SNAP_DEGREES] of one. */
    fun snapRotation(degrees: Float): Float {
        val normalized = normalizeRotation(degrees)
        val nearest = (normalized / 45f).roundToInt() * 45f
        return if (abs(normalized - nearest) <= SNAP_DEGREES) normalizeRotation(nearest) else normalized
    }

    /** [frame] with its size limited to the canvas and at least [MIN_SIZE], moved inside the canvas. */
    fun clamp(frame: LayerFrame): LayerFrame {
        val width = frame.width.coerceIn(MIN_SIZE, 1f)
        val height = frame.height.coerceIn(MIN_SIZE, 1f)
        return LayerFrame(
            x = frame.x.coerceIn(0f, 1f - width),
            y = frame.y.coerceIn(0f, 1f - height),
            width = width,
            height = height,
        )
    }

    /** [frame] moved by fractions of the canvas, stopping at its edges. */
    fun moved(frame: LayerFrame, dx: Float, dy: Float): LayerFrame =
        clamp(frame.copy(x = frame.x + dx, y = frame.y + dy))

    /** [frame] scaled by [factor] around its center, within the canvas. */
    fun scaled(frame: LayerFrame, factor: Float): LayerFrame {
        val maxFactor = min(1f / frame.width, 1f / frame.height)
        val minFactor = max(MIN_SIZE / frame.width, MIN_SIZE / frame.height)
        val applied = factor.coerceIn(min(minFactor, maxFactor), maxFactor)
        val width = frame.width * applied
        val height = frame.height * applied
        val centerX = frame.x + frame.width / 2f
        val centerY = frame.y + frame.height / 2f
        return clamp(LayerFrame(centerX - width / 2f, centerY - height / 2f, width, height))
    }

    /** The frame's center in pixels. */
    fun center(frame: LayerFrame, canvasWidth: Float, canvasHeight: Float): CanvasPoint = CanvasPoint(
        (frame.x + frame.width / 2f) * canvasWidth,
        (frame.y + frame.height / 2f) * canvasHeight,
    )

    /** Where [corner] of the rotated frame is on the canvas, in pixels. */
    fun cornerPosition(
        frame: LayerFrame,
        rotationDegrees: Float,
        corner: LayerCorner,
        canvasWidth: Float,
        canvasHeight: Float,
    ): CanvasPoint = toCanvas(
        frame,
        rotationDegrees,
        canvasWidth,
        canvasHeight,
        corner.signX * frame.width * canvasWidth / 2f,
        corner.signY * frame.height * canvasHeight / 2f,
    )

    /**
     * Where the rotation handle is: [distance] pixels beyond the middle of the
     * rotated frame's top edge, or of its bottom edge when [below].
     */
    fun rotationHandlePosition(
        frame: LayerFrame,
        rotationDegrees: Float,
        canvasWidth: Float,
        canvasHeight: Float,
        distance: Float,
        below: Boolean = false,
    ): CanvasPoint {
        val offset = frame.height * canvasHeight / 2f + distance
        return toCanvas(frame, rotationDegrees, canvasWidth, canvasHeight, 0f, if (below) offset else -offset)
    }

    /**
     * Whether the rotation handle goes below the frame: only when the one
     * above it would be outside the canvas and the one below would not.
     */
    fun rotationHandleBelow(
        frame: LayerFrame,
        rotationDegrees: Float,
        canvasWidth: Float,
        canvasHeight: Float,
        distance: Float,
    ): Boolean {
        fun inside(point: CanvasPoint) =
            point.x in 0f..canvasWidth && point.y in 0f..canvasHeight
        val above = rotationHandlePosition(frame, rotationDegrees, canvasWidth, canvasHeight, distance)
        val below = rotationHandlePosition(frame, rotationDegrees, canvasWidth, canvasHeight, distance, below = true)
        return !inside(above) && inside(below)
    }

    /** Whether [point] lies inside the rotated frame, enlarged by [slop] pixels on every side. */
    fun contains(
        frame: LayerFrame,
        rotationDegrees: Float,
        point: CanvasPoint,
        canvasWidth: Float,
        canvasHeight: Float,
        slop: Float = 0f,
    ): Boolean {
        val (localX, localY) = toLocal(frame, rotationDegrees, point, canvasWidth, canvasHeight)
        return abs(localX) <= frame.width * canvasWidth / 2f + slop &&
            abs(localY) <= frame.height * canvasHeight / 2f + slop
    }

    /** The topmost visible overlay under [point], or null. */
    fun hitTest(
        overlays: List<SceneOverlay>,
        point: CanvasPoint,
        canvasWidth: Float,
        canvasHeight: Float,
    ): SceneOverlay? = overlays.asReversed().firstOrNull { overlay ->
        overlay.visible && contains(overlay.frame, overlay.rotationDegrees, point, canvasWidth, canvasHeight)
    }

    /**
     * [frame] resized by dragging [corner] to [pointer], keeping the opposite
     * corner where it is on the canvas. Works in the frame's rotated axes, so a
     * rotated layer grows along its own sides.
     */
    fun resizedFromCorner(
        frame: LayerFrame,
        rotationDegrees: Float,
        corner: LayerCorner,
        pointer: CanvasPoint,
        canvasWidth: Float,
        canvasHeight: Float,
    ): LayerFrame {
        val halfWidth = frame.width * canvasWidth / 2f
        val halfHeight = frame.height * canvasHeight / 2f
        val anchorX = -corner.signX * halfWidth
        val anchorY = -corner.signY * halfHeight
        val (pointerX, pointerY) = toLocal(frame, rotationDegrees, pointer, canvasWidth, canvasHeight)
        val width = max(MIN_SIZE * canvasWidth, corner.signX * (pointerX - anchorX)).coerceAtMost(canvasWidth)
        val height = max(MIN_SIZE * canvasHeight, corner.signY * (pointerY - anchorY)).coerceAtMost(canvasHeight)
        val newCenter = toCanvas(
            frame,
            rotationDegrees,
            canvasWidth,
            canvasHeight,
            anchorX + corner.signX * width / 2f,
            anchorY + corner.signY * height / 2f,
        )
        return clamp(
            LayerFrame(
                x = (newCenter.x - width / 2f) / canvasWidth,
                y = (newCenter.y - height / 2f) / canvasHeight,
                width = width / canvasWidth,
                height = height / canvasHeight,
            ),
        )
    }

    /**
     * The rotation that points the frame's top toward [pointer], snapped with
     * [snapRotation]; the current rotation when the pointer is at the center.
     */
    fun rotationTowards(
        frame: LayerFrame,
        currentDegrees: Float,
        pointer: CanvasPoint,
        canvasWidth: Float,
        canvasHeight: Float,
    ): Float {
        val center = center(frame, canvasWidth, canvasHeight)
        val dx = pointer.x - center.x
        val dy = pointer.y - center.y
        if (dx == 0f && dy == 0f) return currentDegrees
        // Clockwise from "up", as the canvas's y axis points down.
        val degrees = atan2(dx, -dy) * 180f / PI.toFloat()
        return snapRotation(degrees)
    }

    /** Offsets in the frame's unrotated axes, from its center, mapped to canvas pixels. */
    private fun toCanvas(
        frame: LayerFrame,
        rotationDegrees: Float,
        canvasWidth: Float,
        canvasHeight: Float,
        localX: Float,
        localY: Float,
    ): CanvasPoint {
        val center = center(frame, canvasWidth, canvasHeight)
        val radians = rotationDegrees * PI.toFloat() / 180f
        val cos = cos(radians)
        val sin = sin(radians)
        return CanvasPoint(
            center.x + localX * cos - localY * sin,
            center.y + localX * sin + localY * cos,
        )
    }

    /** [point] in the frame's unrotated axes, relative to its center. */
    private fun toLocal(
        frame: LayerFrame,
        rotationDegrees: Float,
        point: CanvasPoint,
        canvasWidth: Float,
        canvasHeight: Float,
    ): Pair<Float, Float> {
        val center = center(frame, canvasWidth, canvasHeight)
        val dx = point.x - center.x
        val dy = point.y - center.y
        val radians = rotationDegrees * PI.toFloat() / 180f
        val cos = cos(radians)
        val sin = sin(radians)
        return (dx * cos + dy * sin) to (-dx * sin + dy * cos)
    }
}
