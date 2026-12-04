package org.aossie.ogh

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.core.graphics.createBitmap
import com.pedro.encoder.input.gl.render.filters.`object`.ImageObjectFilterRender
import com.pedro.encoder.utils.gl.TranslateTo

/**
 * The single filter that draws a scene's layers, or the pause slate, over the
 * base source. It covers the whole texture and is the only filter Ogh adds.
 *
 * RootEncoder applies one queued filter operation per rendered frame and keeps
 * its queue across a GL stop/start, so changing several per-layer filters would
 * publish intermediate states. Instead, content changes never go through that
 * queue: [content] hands a composed bitmap to the GL thread, which loads it in
 * [drawFilter] of a single frame. The filter itself is only ever added after a
 * `clearFilters()`, so replaying those two operations after a restart is safe.
 *
 * [latchedFrameTimestamp] returns the base source's latest latched frame
 * timestamp, read on the GL thread after the base frame was updated.
 */
internal class SceneOverlayFilter(
    private val latchedFrameTimestamp: () -> Long,
) : ImageObjectFilterRender() {

    val content = FrameContentHandOff<Bitmap>(clockMs = SystemClock::elapsedRealtime)

    init {
        setImage(EMPTY)
        setScale(100f, 100f)
        setPosition(TranslateTo.CENTER)
    }

    override fun initGlFilter(context: Context?) {
        super.initGlFilter(context)
        // A new GL has no texture yet; load whatever this filter last showed.
        setImage(content.current ?: EMPTY)
    }

    override fun drawFilter() {
        content.takeForFrame(latchedFrameTimestamp())?.let(::setImage)
        super.drawFilter()
    }

    companion object {
        /** Fully transparent content for a scene without visible layers. */
        val EMPTY: Bitmap by lazy { createBitmap(1, 1, Bitmap.Config.ARGB_8888) }
    }
}
