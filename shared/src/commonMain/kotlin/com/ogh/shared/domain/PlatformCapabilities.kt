package com.ogh.shared.domain

data class ProviderCapability(
    val supported: Boolean,
    val reason: String? = null,
)

data class PlatformCapabilities(
    val supportedVideoSources: Set<VideoSource> = VideoSource.entries.toSet(),
    val supportsMicrophone: Boolean = true,
    val supportsSystemAudio: Boolean = true,
    val supportsOrientationLock: Boolean = true,
    val supportsKeepScreenAwake: Boolean = true,
    val supportsPauseImageSelection: Boolean = true,
    val supportsLiveVideoSourceSwitch: Boolean = true,
    val supportsLiveAudioToggle: Boolean = true,
    val secureStorageAvailable: Boolean = true,
    val unavailableCaptureReason: String? = null,
    val providerSupport: Map<StreamingProvider, ProviderCapability> = emptyMap(),
) {
    val canStartStream: Boolean
        get() = supportedVideoSources.isNotEmpty()

    fun supportsVideoSource(source: VideoSource): Boolean = source in supportedVideoSources

    fun providerCapability(provider: StreamingProvider): ProviderCapability =
        providerSupport[provider] ?: ProviderCapability(supported = true)
}
