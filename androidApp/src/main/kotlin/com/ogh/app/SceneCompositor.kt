package org.aossie.ogh

import com.ogh.shared.domain.LayerFrame
import com.ogh.shared.domain.OverlayContent
import com.ogh.shared.domain.SceneOverlay

/**
 * A rectangle in RootEncoder object-filter units: percentages of the encoded
 * frame, [x] and [y] being the top-left corner.
 */
internal data class PercentRect(val x: Float, val y: Float, val width: Float, val height: Float)

/**
 * Fits content of [contentWidth]×[contentHeight] pixels inside [frame] on a
 * [canvasWidth]×[canvasHeight] output without distortion, centered in the
 * frame, and returns its placement in percent of the output.
 */
internal fun fitOverlay(
    frame: LayerFrame,
    contentWidth: Int,
    contentHeight: Int,
    canvasWidth: Int,
    canvasHeight: Int,
): PercentRect {
    require(contentWidth > 0 && contentHeight > 0 && canvasWidth > 0 && canvasHeight > 0)
    val frameWidth = frame.width * canvasWidth
    val frameHeight = frame.height * canvasHeight
    val contentAspect = contentWidth.toFloat() / contentHeight
    val (width, height) = if (frameWidth / frameHeight > contentAspect) {
        frameHeight * contentAspect to frameHeight
    } else {
        frameWidth to frameWidth / contentAspect
    }
    val left = frame.x * canvasWidth + (frameWidth - width) / 2f
    val top = frame.y * canvasHeight + (frameHeight - height) / 2f
    return PercentRect(
        x = left / canvasWidth * 100f,
        y = top / canvasHeight * 100f,
        width = width / canvasWidth * 100f,
        height = height / canvasHeight * 100f,
    )
}

/**
 * The canvas overlays are laid out on, in pixels.
 *
 * Overlay filters draw on the landscape [encodedWidth]×[encodedHeight] texture.
 * For a camera held upright, RootEncoder then fits that texture into a 9:16
 * picture centered in the encoded frame, so layers must be laid out on a
 * portrait canvas of the swapped size to keep their aspect ratio there.
 */
internal fun overlayCanvas(encodedWidth: Int, encodedHeight: Int, portraitCameraPicture: Boolean): Pair<Int, Int> =
    if (portraitCameraPicture) encodedHeight to encodedWidth else encodedWidth to encodedHeight

/**
 * The GL operations the compositor needs, kept abstract so the ordering rules
 * are covered by JVM tests. Filters added or removed through a target are
 * applied in call order; a removed filter is released and never added again.
 */
internal interface OverlayFilterTarget<F : Any> {
    /** Creates a positioned filter for [overlay], or null when its content cannot be loaded. */
    fun create(overlay: SceneOverlay): F?

    /** Moves an existing filter to [overlay]'s frame. */
    fun place(filter: F, overlay: SceneOverlay)

    fun add(index: Int, filter: F)

    fun remove(filter: F)
}

/**
 * Owns every filter on the pipeline: a scene's overlays, bottom first, with the
 * pause slate always on top while video is hidden.
 *
 * [apply] changes only what differs from the overlays already drawn: an
 * overlay whose content is unchanged keeps its filter and is only moved, so
 * switching scenes or editing one overlay never reloads the others. Not
 * thread-safe; the service calls it under its own lock.
 */
internal class SceneCompositor<F : Any>(private val target: OverlayFilterTarget<F>) {

    private data class Drawn<F>(val overlay: SceneOverlay, val filter: F)

    private var drawn: List<Drawn<F>> = emptyList()
    private var slate: F? = null

    /** IDs of the overlays currently drawn, bottom first. */
    val drawnOverlayIds: List<String>
        get() = drawn.map { it.overlay.id }

    val isSlateShown: Boolean
        get() = slate != null

    /**
     * Draws the visible [overlays] in order and returns the IDs of those whose
     * content could not be loaded; they are left out and retried on the next call.
     */
    fun apply(overlays: List<SceneOverlay>): Set<String> {
        val wanted = overlays.filter(SceneOverlay::visible)

        // Keep a drawn filter only for the same overlay with the same content, and
        // only while it stays in the same relative order; anything else is redrawn.
        val kept = mutableMapOf<String, Drawn<F>>()
        var lastKeptIndex = -1
        for (overlay in wanted) {
            val index = drawn.indexOfFirst { it.overlay.id == overlay.id && it.overlay.content == overlay.content }
            if (index > lastKeptIndex) {
                kept[overlay.id] = drawn[index]
                lastKeptIndex = index
            }
        }
        drawn.filterNot { kept[it.overlay.id] === it }.forEach { target.remove(it.filter) }

        val unavailable = mutableSetOf<String>()
        val next = mutableListOf<Drawn<F>>()
        for (overlay in wanted) {
            val existing = kept[overlay.id]
            if (existing != null) {
                if (existing.overlay.frame != overlay.frame) target.place(existing.filter, overlay)
                next += Drawn(overlay, existing.filter)
            } else {
                val filter = target.create(overlay)
                if (filter == null) {
                    unavailable += overlay.id
                } else {
                    target.add(next.size, filter)
                    next += Drawn(overlay, filter)
                }
            }
        }
        drawn = next
        return unavailable
    }

    /** Places every drawn overlay again, after the canvas it is laid out on changed. */
    fun relayout() {
        drawn.forEach { target.place(it.filter, it.overlay) }
    }

    /** Draws [filter] above every overlay, replacing any earlier slate. */
    fun showSlate(filter: F) {
        slate?.let(target::remove)
        target.add(drawn.size, filter)
        slate = filter
    }

    /** Removes the slate; the overlays underneath stay as they are. */
    fun hideSlate() {
        slate?.let(target::remove)
        slate = null
    }

    /**
     * Forgets every filter without touching the target, for when the pipeline
     * that held them was released or replaced.
     */
    fun reset() {
        drawn = emptyList()
        slate = null
    }
}

/** A short, log-safe description of overlay kinds; never includes URIs or text. */
internal fun describeOverlays(ids: Collection<String>, overlays: List<SceneOverlay>): String =
    overlays.filter { it.id in ids }.joinToString { overlay ->
        when (overlay.content) {
            is OverlayContent.Image -> "image"
            is OverlayContent.Text -> "text"
        }
    }
