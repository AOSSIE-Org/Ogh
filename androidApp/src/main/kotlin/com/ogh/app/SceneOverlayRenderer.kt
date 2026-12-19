package org.aossie.ogh

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import androidx.core.graphics.createBitmap
import androidx.core.graphics.toColorInt
import androidx.core.graphics.withRotation
import androidx.core.net.toUri
import com.ogh.shared.domain.OverlayContent
import com.ogh.shared.domain.SceneOverlay
import kotlin.math.ceil

/**
 * Composes a scene's visible layers, bottom first, into one transparent bitmap
 * for [SceneOverlayFilter], with each layer's crop and rotation applied. The
 * scene editor previews layers with the same renderer, so the preview matches
 * the output. Images are decoded downsampled and kept only while the current
 * composition uses them; text is drawn with the platform font.
 */
internal class SceneOverlayRenderer(context: Context) {

    /** A composed layer bitmap and the visible layers whose content could not be loaded. */
    class Composition(val bitmap: Bitmap, val unavailable: Set<String>)

    private val slateFactory = PauseSlateFactory(context.applicationContext)
    private var decodeWidth = 0
    private var decodeHeight = 0
    private val images = RetainedImages { uri ->
        slateFactory.decodeSampled(uri.toUri(), decodeWidth, decodeHeight)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val imagePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    /** Number of decoded images currently held; only the current composition's images are kept. */
    val retainedImageCount: Int
        get() = images.size

    fun compose(overlays: List<SceneOverlay>, canvasWidth: Int, canvasHeight: Int): Composition {
        if (decodeWidth != canvasWidth || decodeHeight != canvasHeight) {
            // Images were decoded for another canvas size; decode again at this one.
            images.clear()
            decodeWidth = canvasWidth
            decodeHeight = canvasHeight
        }
        val visible = overlays.filter(SceneOverlay::visible)
        images.retainOnly(visible.mapNotNull { (it.content as? OverlayContent.Image)?.uri }.toSet())

        val plan = planLayers(visible, canvasWidth, canvasHeight) { overlay ->
            when (val content = overlay.content) {
                is OverlayContent.Image -> images.get(content.uri)?.let { image ->
                    croppedBounds(image.width, image.height, overlay.crop).let { it.width to it.height }
                }
                is OverlayContent.Text -> measureText(content.text)
            }
        }
        if (plan.layers.isEmpty()) return Composition(SceneOverlayFilter.EMPTY, plan.unavailable)

        val bitmap = createBitmap(canvasWidth, canvasHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        plan.layers.forEach { (overlay, rect) ->
            val target = RectF(rect.left, rect.top, rect.left + rect.width, rect.top + rect.height)
            // The content is centered in its frame, so this turns it around the frame's center.
            canvas.withRotation(overlay.rotationDegrees, target.centerX(), target.centerY()) {
                when (val content = overlay.content) {
                    is OverlayContent.Image -> images.get(content.uri)?.let { image ->
                        val kept = croppedBounds(image.width, image.height, overlay.crop)
                        drawBitmap(image, Rect(kept.left, kept.top, kept.right, kept.bottom), target, imagePaint)
                    }
                    is OverlayContent.Text -> drawText(this, content, target)
                }
            }
        }
        return Composition(bitmap, plan.unavailable)
    }

    fun clear() = images.clear()

    private fun measureText(text: String): Pair<Int, Int> {
        textPaint.textSize = MEASURE_TEXT_SIZE
        val width = ceil(textPaint.measureText(text)).toInt().coerceAtLeast(1)
        val height = ceil(textPaint.descent() - textPaint.ascent()).toInt().coerceAtLeast(1)
        return width to height
    }

    /** Draws [content] scaled to exactly fill [target], which already has the text's aspect ratio. */
    private fun drawText(canvas: Canvas, content: OverlayContent.Text, target: RectF) {
        val (measuredWidth, _) = measureText(content.text)
        val scale = target.width() / measuredWidth
        textPaint.textSize = MEASURE_TEXT_SIZE * scale
        textPaint.color = runCatching { content.colorHex.toColorInt() }.getOrDefault(Color.WHITE)
        canvas.drawText(content.text, target.left, target.top - textPaint.ascent(), textPaint)
    }

    private companion object {
        const val MEASURE_TEXT_SIZE = 100f
    }
}
