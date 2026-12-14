package com.ogh.shared.media

import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.PlatformCapabilities
import com.ogh.shared.domain.StreamState
import com.ogh.shared.domain.StreamingStats
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Result of checking host permissions and OS prerequisites for capture. */
sealed interface MediaPermissionState {
    data object Granted : MediaPermissionState
    data class Required(val reason: String) : MediaPermissionState
    data class Denied(val reason: String) : MediaPermissionState
    data class Unsupported(val reason: String) : MediaPermissionState
}

/** Receives live session transitions and encoder/network telemetry from a backend. */
interface MediaBackendListener {
    fun onStateChanged(state: StreamState, message: String)
    fun onStatsUpdated(stats: StreamingStats)
}

/**
 * Platform-neutral boundary for native media capture, encoding, and direct RTMP fan-out.
 *
 * Platform implementations own capture devices, audio pipelines, permissions, and RTMP sockets
 * while keeping UI and session state in shared Kotlin code.
 */
interface PlatformMediaBackend {
    val capabilities: StateFlow<PlatformCapabilities>

    fun setListener(listener: MediaBackendListener?)

    suspend fun checkCapturePermissions(
        videoSource: VideoSource,
        audioSettings: AudioSettings,
    ): MediaPermissionState

    suspend fun startSession(
        endpoints: List<String>,
        videoSettings: VideoSettings,
        audioSettings: AudioSettings,
    ): Result<Unit>

    suspend fun stopSession()

    suspend fun setVideoHidden(hidden: Boolean): Boolean

    suspend fun switchVideoSource(source: VideoSource): Boolean

    suspend fun updateLiveAudio(audioSettings: AudioSettings): Boolean

    fun close()
}

/**
 * Explicit placeholder backend used when no native capture implementation is registered.
 *
 * Always fails closed and reports [PlatformCapabilities.desktopFoundation] so the UI
 * never pretends capture or streaming is supported.
 */
class UnsupportedMediaBackend(
    initialCapabilities: PlatformCapabilities = PlatformCapabilities.desktopFoundation(),
) : PlatformMediaBackend {

    private val _capabilities = MutableStateFlow(initialCapabilities)
    override val capabilities: StateFlow<PlatformCapabilities> = _capabilities.asStateFlow()

    override fun setListener(listener: MediaBackendListener?) = Unit

    override suspend fun checkCapturePermissions(
        videoSource: VideoSource,
        audioSettings: AudioSettings,
    ): MediaPermissionState = MediaPermissionState.Unsupported(
        _capabilities.value.unavailableStreamingReason
            ?: PlatformCapabilities.DESKTOP_CAPTURE_UNAVAILABLE,
    )

    override suspend fun startSession(
        endpoints: List<String>,
        videoSettings: VideoSettings,
        audioSettings: AudioSettings,
    ): Result<Unit> = Result.failure(
        UnsupportedOperationException(
            _capabilities.value.unavailableStreamingReason
                ?: PlatformCapabilities.DESKTOP_CAPTURE_UNAVAILABLE,
        ),
    )

    override suspend fun stopSession() = Unit

    override suspend fun setVideoHidden(hidden: Boolean): Boolean = false

    override suspend fun switchVideoSource(source: VideoSource): Boolean = false

    override suspend fun updateLiveAudio(audioSettings: AudioSettings): Boolean = false

    override fun close() = Unit
}
