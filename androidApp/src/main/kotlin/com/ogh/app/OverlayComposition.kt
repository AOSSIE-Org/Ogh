package org.aossie.ogh

import com.ogh.shared.domain.LayerFrame
import com.ogh.shared.domain.OverlayContent
import com.ogh.shared.domain.SceneOverlay
import com.ogh.shared.domain.SceneTransition
import com.ogh.shared.domain.SceneTransitionType
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.max
import kotlin.math.roundToInt

/** A rectangle in composition pixels. */
internal data class PixelRect(val left: Float, val top: Float, val width: Float, val height: Float)

/**
 * Fits content of [contentWidth]×[contentHeight] inside [frame] on a
 * [canvasWidth]×[canvasHeight] composition without distortion, centered in the frame.
 */
internal fun fitOverlay(
    frame: LayerFrame,
    contentWidth: Int,
    contentHeight: Int,
    canvasWidth: Int,
    canvasHeight: Int,
): PixelRect {
    require(contentWidth > 0 && contentHeight > 0 && canvasWidth > 0 && canvasHeight > 0)
    val frameWidth = frame.width * canvasWidth
    val frameHeight = frame.height * canvasHeight
    val contentAspect = contentWidth.toFloat() / contentHeight
    val (width, height) = if (frameWidth / frameHeight > contentAspect) {
        frameHeight * contentAspect to frameHeight
    } else {
        frameWidth to frameWidth / contentAspect
    }
    return PixelRect(
        left = frame.x * canvasWidth + (frameWidth - width) / 2f,
        top = frame.y * canvasHeight + (frameHeight - height) / 2f,
        width = width,
        height = height,
    )
}

/**
 * The composition size, in pixels, for an encoded [encodedWidth]×[encodedHeight] canvas.
 *
 * The overlay filter covers the landscape encoded texture. For a camera held
 * upright, RootEncoder then fits that texture into a 9:16 picture centered in
 * the encoded frame, so the composition is portrait (the swapped size) to keep
 * layers undistorted there. The long edge is capped at [maxLongEdge]: layers
 * are scaled to the texture by the GPU, and a 4K composition would cost tens
 * of megabytes per change.
 */
internal fun overlayCanvas(
    encodedWidth: Int,
    encodedHeight: Int,
    portraitCameraPicture: Boolean,
    maxLongEdge: Int = MAX_COMPOSITION_LONG_EDGE,
): Pair<Int, Int> {
    val (width, height) = if (portraitCameraPicture) encodedHeight to encodedWidth else encodedWidth to encodedHeight
    val scale = minOf(1f, maxLongEdge.toFloat() / max(width, height))
    return max(1, (width * scale).roundToInt()) to max(1, (height * scale).roundToInt())
}

internal const val MAX_COMPOSITION_LONG_EDGE = 1920

/** One layer to draw, bottom first, in composition pixels. */
internal data class PlannedLayer(val overlay: SceneOverlay, val rect: PixelRect)

/** What to draw for a scene, and which visible layers could not be loaded. */
internal data class LayerPlan(val layers: List<PlannedLayer>, val unavailable: Set<String>)

/**
 * Plans the visible [overlays] bottom first. [contentSize] gives the pixel size
 * of a layer's content, or null when it cannot be loaded; such layers are left
 * out and reported, never replaced.
 */
internal fun planLayers(
    overlays: List<SceneOverlay>,
    canvasWidth: Int,
    canvasHeight: Int,
    contentSize: (SceneOverlay) -> Pair<Int, Int>?,
): LayerPlan {
    val unavailable = mutableSetOf<String>()
    val layers = overlays.filter(SceneOverlay::visible).mapNotNull { overlay ->
        val size = contentSize(overlay)
        if (size == null || size.first <= 0 || size.second <= 0) {
            unavailable += overlay.id
            null
        } else {
            PlannedLayer(overlay, fitOverlay(overlay.frame, size.first, size.second, canvasWidth, canvasHeight))
        }
    }
    return LayerPlan(layers, unavailable)
}

/**
 * Hands composed content from the service to the GL thread so that a change is
 * applied in exactly one rendered frame.
 *
 * [submit] stores the latest content (an earlier, not yet applied submission is
 * replaced). The GL thread calls [takeForFrame] once per frame, before drawing.
 * Content submitted with a gate is held back until the base source delivers a
 * frame with a timestamp other than the given one, so a new scene's layers never
 * appear over a frame the previous source delivered; until then the previously
 * applied content (for example an opaque cover) stays. [awaitApplied] lets a
 * caller wait until its submission was drawn.
 */
internal class FrameContentHandOff<T : Any> {
    private class Pending<T>(
        val content: T,
        val generation: Long,
        val gateTimestamp: Long?,
    )

    private val pending = AtomicReference<Pending<T>?>(null)
    private val lock = ReentrantLock()
    private val applied = lock.newCondition()
    private var nextGeneration = 0L
    private var appliedGeneration = 0L

    /** The content most recently applied to a frame, reloaded after the GL is recreated. */
    @Volatile
    var current: T? = null
        private set

    /**
     * Submits [content] and returns its generation. With [gateOnFrameAfter], the
     * content waits for a frame whose timestamp differs from that value.
     */
    fun submit(content: T, gateOnFrameAfter: Long? = null): Long {
        val generation = lock.withLock { ++nextGeneration }
        pending.set(Pending(content, generation, gateOnFrameAfter))
        return generation
    }

    /**
     * Called by the GL thread once per frame with the base source's latched frame
     * timestamp; returns content to load for this frame, or null to keep the current one.
     */
    fun takeForFrame(latchedFrameTimestamp: Long): T? {
        val next = pending.get() ?: return null
        val gated = next.gateTimestamp != null && next.gateTimestamp == latchedFrameTimestamp
        if (gated) return null
        // A newer submission replaces this one and is taken on a later frame.
        if (!pending.compareAndSet(next, null)) return null
        current = next.content
        lock.withLock {
            appliedGeneration = max(appliedGeneration, next.generation)
            applied.signalAll()
        }
        return next.content
    }

    /** Waits until [generation] (or a later submission) was applied; false on timeout. */
    fun awaitApplied(generation: Long, timeoutMs: Long): Boolean = lock.withLock {
        var remainingNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (appliedGeneration < generation) {
            if (remainingNanos <= 0) return false
            remainingNanos = try {
                applied.awaitNanos(remainingNanos)
            } catch (_: InterruptedException) {
                // For example the orientation executor shut down while the service is
                // destroyed: report "not applied" and keep the interrupt for the caller.
                Thread.currentThread().interrupt()
                return false
            }
        }
        true
    }
}

/** The last value [awaitSettled] read, and whether it stayed unchanged long enough. */
internal data class SettledValue(val value: Long, val settled: Boolean)

/**
 * Polls [read] until its value has not changed for [quietMs] and returns it.
 * Gives up after [timeoutMs] or on interrupt (keeping the interrupt), returning
 * the last value read as not settled.
 */
internal fun awaitSettled(
    read: () -> Long,
    quietMs: Long,
    timeoutMs: Long,
    pollMs: Long,
    now: () -> Long,
    sleep: (Long) -> Unit,
): SettledValue {
    val start = now()
    var value = read()
    var unchangedSince = start
    while (true) {
        val time = now()
        if (time - unchangedSince >= quietMs) return SettledValue(value, settled = true)
        if (time - start >= timeoutMs) return SettledValue(value, settled = false)
        try {
            sleep(pollMs)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return SettledValue(value, settled = false)
        }
        val next = read()
        if (next != value) {
            value = next
            unchangedSince = now()
        }
    }
}

/**
 * How a scene selection animates. A crossfade blends the two layer sets over
 * the same base source; a change of base source fades the output to black,
 * switches under the cover, and fades in from black on the new source.
 */
internal data class TransitionPlan(val crossfadeMs: Int, val fadeOutMs: Int, val fadeInMs: Int) {
    val animates: Boolean
        get() = crossfadeMs > 0 || fadeOutMs > 0 || fadeInMs > 0

    companion object {
        val CUT = TransitionPlan(0, 0, 0)
    }
}

/**
 * Plans a scene selection. Only a session that is publishing with its video
 * shown animates: the preview before going live and a hidden video (the slate
 * covers everything) switch immediately.
 */
internal fun planTransition(
    transition: SceneTransition?,
    changesSource: Boolean,
    isStreaming: Boolean,
    isVideoHidden: Boolean,
): TransitionPlan {
    if (transition == null || transition.type == SceneTransitionType.CUT || !isStreaming || isVideoHidden) {
        return TransitionPlan.CUT
    }
    val duration = transition.durationMs
    return if (changesSource) {
        TransitionPlan(crossfadeMs = 0, fadeOutMs = duration / 2, fadeInMs = duration - duration / 2)
    } else {
        TransitionPlan(crossfadeMs = duration, fadeOutMs = 0, fadeInMs = 0)
    }
}

/** Shortest interval between composed transition frames: at most about 30 per second. */
internal const val TRANSITION_FRAME_MS = 33L

/** Bounds the frames composed for one phase, so a stalled clock cannot compose frames forever. */
internal const val MAX_TRANSITION_FRAMES = 60

/**
 * Runs one transition phase lasting [durationMs]. Each frame gets the eased
 * progress for the time elapsed so far, so the phase lasts its duration
 * whatever the render rate; [showFrame] returns once the frame is drawn, and
 * frames are at least [TRANSITION_FRAME_MS] apart. The caller shows the final
 * state. Stops early on interrupt, keeping the interrupt.
 */
internal fun runTransitionPhase(
    durationMs: Int,
    now: () -> Long,
    sleep: (Long) -> Unit,
    showFrame: (progress: Float) -> Unit,
) {
    if (durationMs <= 0) return
    val start = now()
    repeat(MAX_TRANSITION_FRAMES) {
        val frameStart = now()
        val elapsed = frameStart - start
        if (elapsed >= durationMs) return
        showFrame(easeInOut(elapsed.toFloat() / durationMs))
        val spent = now() - frameStart
        if (spent < TRANSITION_FRAME_MS) {
            try {
                sleep(TRANSITION_FRAME_MS - spent)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }
}

/** Smoothstep: a fade starts and ends gently. */
internal fun easeInOut(progress: Float): Float {
    val t = progress.coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/**
 * Accepts only revisions at least as new as the latest one accepted, so an
 * overlay update queued earlier can never replace one applied later (for
 * example the layers set when a session starts or a source switch begins).
 */
internal class LatestRevision {
    private var latest = Long.MIN_VALUE

    /** Accepts [revision] and records it, or rejects it when a newer one was already accepted. */
    fun accept(revision: Long): Boolean {
        if (revision < latest) return false
        latest = revision
        return true
    }
}

/**
 * Decoded layer images, keyed by document URI, kept only while the current
 * composition uses them: [retainOnly] drops every other entry, so switching
 * scenes or editing layers never accumulates images.
 */
internal class RetainedImages<V : Any>(private val load: (String) -> V?) {
    private val entries = mutableMapOf<String, V>()

    val size: Int
        get() = entries.size

    /** The image for [uri], loading it if needed; null when it cannot be read. */
    fun get(uri: String): V? = entries[uri] ?: load(uri)?.also { entries[uri] = it }

    /** Forgets every image not in [uris]. */
    fun retainOnly(uris: Set<String>) {
        entries.keys.retainAll(uris)
    }

    fun clear() = entries.clear()
}

/** A short, log-safe description of overlay kinds; never includes URIs or text. */
internal fun describeOverlays(ids: Collection<String>, overlays: List<SceneOverlay>): String =
    overlays.filter { it.id in ids }.joinToString { overlay ->
        when (overlay.content) {
            is OverlayContent.Image -> "image"
            is OverlayContent.Text -> "text"
        }
    }
