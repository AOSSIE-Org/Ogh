package org.aossie.ogh

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import androidx.core.graphics.toColorInt
import androidx.core.net.toUri
import com.ogh.shared.domain.OverlayContent
import com.ogh.shared.domain.SceneOverlay
import com.pedro.encoder.input.gl.render.filters.`object`.BaseObjectFilterRender
import com.pedro.encoder.input.gl.render.filters.`object`.ImageObjectFilterRender
import com.pedro.encoder.input.gl.render.filters.`object`.TextObjectFilterRender
import com.pedro.library.view.GlInterface
import java.util.IdentityHashMap
import kotlin.math.ceil

/**
 * Creates RootEncoder object filters for scene overlays and places them on the
 * encoded canvas. Images are decoded downsampled to the canvas size; text is
 * rendered by RootEncoder at a fixed size and scaled to its frame.
 */
internal class GlOverlayFilters(
    private val context: Context,
    private val glInterface: () -> GlInterface,
    private val canvasSize: () -> Pair<Int, Int>,
) : OverlayFilterTarget<BaseObjectFilterRender> {

    /** Content size in pixels per live filter, used to keep its aspect ratio when placed. */
    private val contentSizes = IdentityHashMap<BaseObjectFilterRender, Pair<Int, Int>>()

    override fun create(overlay: SceneOverlay): BaseObjectFilterRender? {
        val (canvasWidth, canvasHeight) = canvasSize()
        val (filter, size) = when (val content = overlay.content) {
            is OverlayContent.Image -> {
                val bitmap = PauseSlateFactory(context)
                    .decodeSampled(content.uri.toUri(), canvasWidth, canvasHeight)
                    ?: return null
                ImageObjectFilterRender().apply { setImage(bitmap) } to (bitmap.width to bitmap.height)
            }
            is OverlayContent.Text -> {
                val color = runCatching { content.colorHex.toColorInt() }.getOrDefault(Color.WHITE)
                TextObjectFilterRender().apply {
                    setText(content.text, TEXT_SIZE_PX, color)
                } to measureText(content.text)
            }
        }
        contentSizes[filter] = size
        place(filter, overlay)
        return filter
    }

    override fun place(filter: BaseObjectFilterRender, overlay: SceneOverlay) {
        val (contentWidth, contentHeight) = contentSizes[filter] ?: return
        val (canvasWidth, canvasHeight) = canvasSize()
        val rect = fitOverlay(overlay.frame, contentWidth, contentHeight, canvasWidth, canvasHeight)
        filter.setScale(rect.width, rect.height)
        filter.setPosition(rect.x, rect.y)
    }

    override fun add(index: Int, filter: BaseObjectFilterRender) {
        glInterface().addFilter(index, filter)
    }

    override fun remove(filter: BaseObjectFilterRender) {
        contentSizes.remove(filter)
        glInterface().removeFilter(filter)
    }

    /** The bitmap size RootEncoder renders [text] into at [TEXT_SIZE_PX]. */
    private fun measureText(text: String): Pair<Int, Int> {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = TEXT_SIZE_PX }
        val width = ceil(paint.measureText(text)).toInt().coerceAtLeast(1)
        val height = ceil(paint.descent() - paint.ascent()).toInt().coerceAtLeast(1)
        return width to height
    }

    private companion object {
        /** Large enough to stay sharp when a bar-sized frame is scaled up to 1080p. */
        const val TEXT_SIZE_PX = 72f
    }
}
