package org.aossie.ogh.desktop.media

import java.awt.BasicStroke
import java.awt.Color
import java.awt.GradientPaint
import java.awt.RenderingHints
import java.awt.geom.Path2D
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * Generates packed BGRA video frames for desktop Hide Video / Pause Slate states.
 *
 * Uses the same single-stroke spiral Ogh mark on a dark background by default, or
 * aspect-fits a user-selected local image file when readable.
 */
object DesktopPauseSlate {

    fun createBgraFrame(
        width: Int,
        height: Int,
        customImagePath: String? = null,
    ): ByteArray {
        val canvas = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val g = canvas.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)

            g.color = Color(0x0A, 0x0A, 0x0C)
            g.fillRect(0, 0, width, height)

            val loadedCustom = customImagePath
                ?.takeIf(String::isNotBlank)
                ?.let(::loadLocalImage)
            if (loadedCustom != null) {
                drawAspectFit(g, loadedCustom, width, height)
            } else {
                drawOghMark(g, width, height)
            }
        } finally {
            g.dispose()
        }

        return argbImageToBgra(canvas)
    }

    private fun loadLocalImage(path: String): BufferedImage? = runCatching {
        val normalized = if (path.startsWith("file://")) java.net.URI(path).path else path
        val file = File(normalized)
        if (!file.isFile || !file.canRead()) return@runCatching null
        ImageIO.read(file)
    }.getOrNull()

    private fun drawAspectFit(
        g: java.awt.Graphics2D,
        image: BufferedImage,
        canvasW: Int,
        canvasH: Int,
    ) {
        if (image.width <= 0 || image.height <= 0) return
        val scale = minOf(canvasW.toDouble() / image.width, canvasH.toDouble() / image.height)
        val drawW = (image.width * scale).toInt().coerceAtLeast(1)
        val drawH = (image.height * scale).toInt().coerceAtLeast(1)
        val x = (canvasW - drawW) / 2
        val y = (canvasH - drawH) / 2
        g.drawImage(image, x, y, drawW, drawH, null)
    }

    private fun drawOghMark(g: java.awt.Graphics2D, width: Int, height: Int) {
        val markSize = (minOf(width, height) * 0.24).toFloat()
        val scaleX = markSize / 54f
        val scaleY = markSize / 60f
        val left = (width - markSize) / 2f
        val top = (height - markSize) / 2f

        val path = Path2D.Float().apply {
            moveTo(left + 4f * scaleX, top + 3f * scaleY)
            lineTo(left + 49f * scaleX, top + 30f * scaleY)
            lineTo(left + 4f * scaleX, top + 57f * scaleY)
            lineTo(left + 4f * scaleX, top + 15f * scaleY)
            lineTo(left + 35f * scaleX, top + 33f * scaleY)
            lineTo(left + 12f * scaleX, top + 47f * scaleY)
            lineTo(left + 12f * scaleX, top + 27f * scaleY)
            lineTo(left + 24f * scaleX, top + 34f * scaleY)
        }

        val strokeWidth = (6f * minOf(scaleX, scaleY)).coerceAtLeast(2f)
        g.stroke = BasicStroke(strokeWidth, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        g.paint = GradientPaint(
            left,
            top,
            Color(0xEC, 0x48, 0x99),
            left + markSize,
            top + markSize,
            Color(0x8B, 0x5C, 0xF6),
        )
        g.draw(path)
    }

    internal fun argbImageToBgra(image: BufferedImage): ByteArray {
        val w = image.width
        val h = image.height
        val argb = IntArray(w * h)
        image.getRGB(0, 0, w, h, argb, 0, w)
        val bgra = ByteArray(w * h * 4)
        var out = 0
        for (pixel in argb) {
            bgra[out++] = (pixel and 0xFF).toByte() // B
            bgra[out++] = ((pixel ushr 8) and 0xFF).toByte() // G
            bgra[out++] = ((pixel ushr 16) and 0xFF).toByte() // R
            bgra[out++] = ((pixel ushr 24) and 0xFF).toByte() // A
        }
        return bgra
    }
}
