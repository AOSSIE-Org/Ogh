package com.ogh.shared.domain

/**
 * Explicit runtime capabilities exposed by the current host platform.
 *
 * UI and session controllers query these flags so unsupported features remain
 * visibly unavailable instead of appearing functional.
 */
data class PlatformCapabilities(
    val screenCaptureAvailable: Boolean = true,
    val availableVideoSources: List<VideoSource> = VideoSource.entries,
    val microphoneAvailable: Boolean = true,
    val systemAudioAvailable: Boolean = true,
    val supportsLiveStreaming: Boolean = true,
    val supportsOrientationLock: Boolean = true,
    val supportsKeepScreenAwake: Boolean = true,
    val supportsPauseImagePicker: Boolean = true,
    val supportsSecureCredentialPersistence: Boolean = true,
    val supportedProviders: Set<StreamingProvider> = StreamingProvider.entries.toSet(),
    val unavailableStreamingReason: String? = null,
) {
    val hasCamera: Boolean
        get() = availableVideoSources.any(VideoSource::usesCamera)

    companion object {
        const val DESKTOP_CAPTURE_UNAVAILABLE =
            "Desktop capture and RTMP streaming backends are not implemented on this platform yet."

        fun desktopFoundation(): PlatformCapabilities = PlatformCapabilities(
            screenCaptureAvailable = false,
            availableVideoSources = emptyList(),
            microphoneAvailable = false,
            systemAudioAvailable = false,
            supportsLiveStreaming = false,
            supportsOrientationLock = false,
            supportsKeepScreenAwake = false,
            supportsPauseImagePicker = false,
            supportsSecureCredentialPersistence = false,
            supportedProviders = emptySet(),
            unavailableStreamingReason = DESKTOP_CAPTURE_UNAVAILABLE,
        )
    }
}
