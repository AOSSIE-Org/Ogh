package org.aossie.ogh.desktop.media

import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.media.PlatformMediaBackend
import kotlinx.coroutines.flow.StateFlow

/** Immutable raw BGRA frame snapshot delivered to Compose Desktop preview. */
data class DesktopPreviewFrame(
    val width: Int,
    val height: Int,
    val bgraBytes: ByteArray,
    val sequence: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DesktopPreviewFrame) return false
        return width == other.width && height == other.height && sequence == other.sequence
    }

    override fun hashCode(): Int = (width * 31 + height) * 31 + sequence.hashCode()
}

/** Optional capability extension for desktop media backends that expose live preview frames. */
interface DesktopPreviewMediaBackend : PlatformMediaBackend {
    val previewFrame: StateFlow<DesktopPreviewFrame?>

    fun updatePreviewConfig(videoSettings: VideoSettings)
    fun stopPreview()
}

