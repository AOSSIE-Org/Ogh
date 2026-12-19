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
import androidx.core.net.toUri
import com.ogh.shared.domain.OverlayContent
import com.ogh.shared.domain.SceneOverlay
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Composes a scene's visible layers, bottom first, into one transparent bitmap
 * for [SceneOverlayFilter]. Images are decoded downsampled and kept only while
 * the current composition uses them; text is drawn with the platform font.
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
    private val blendPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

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
                is OverlayContent.Image -> images.get(content.uri)?.let { it.width to it.height }
                is OverlayContent.Text -> measureText(content.text)
            }
        }
        if (plan.layers.isEmpty()) return Composition(SceneOverlayFilter.EMPTY, plan.unavailable)

        val bitmap = createBitmap(canvasWidth, canvasHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        plan.layers.forEach { (overlay, rect) ->
            val target = RectF(rect.left, rect.top, rect.left + rect.width, rect.top + rect.height)
            when (val content = overlay.content) {
                is OverlayContent.Image -> images.get(content.uri)?.let { image ->
                    canvas.drawBitmap(image, null, target, imagePaint)
                }
                is OverlayContent.Text -> drawText(canvas, content, target)
            }
        }
        return Composition(bitmap, plan.unavailable)
    }

    fun clear() = images.clear()

    /**
     * One frame of a crossfade from [from] to [to] at [progress] (0..1), drawn at
     * [width]×[height]. Both are full-canvas layer images, so the base video
     * stays visible where neither has content.
     */
    fun crossfadeFrame(from: Bitmap, to: Bitmap, progress: Float, width: Int, height: Int): Bitmap {
        val frame = createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(frame)
        val target = Rect(0, 0, width, height)
        blendPaint.alpha = ((1f - progress) * 255).roundToInt()
        canvas.drawBitmap(from, null, target, blendPaint)
        blendPaint.alpha = (progress * 255).roundToInt()
        canvas.drawBitmap(to, null, target, blendPaint)
        return frame
    }

    /**
     * One frame of a fade through black: [layers] under black at [blackness]
     * (0 = none, 1 = opaque). The black covers the whole canvas, so it darkens
     * the base video as well.
     */
    fun fadeFrame(layers: Bitmap, blackness: Float, width: Int, height: Int): Bitmap {
        val frame = createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(frame)
        canvas.drawBitmap(layers, null, Rect(0, 0, width, height), imagePaint)
        canvas.drawColor(Color.argb((blackness.coerceIn(0f, 1f) * 255).roundToInt(), 0, 0, 0))
        return frame
    }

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
