package com.ogh.shared.domain

import com.ogh.shared.data.AppSettingsStore
import com.ogh.shared.data.DestinationRepository
import com.ogh.shared.validation.RtmpValidator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class StreamSessionCoordinator(
    private val scope: CoroutineScope,
    private val settingsStore: AppSettingsStore? = null,
    private val clockMs: () -> Long = { 0L },
    private val onLog: (subsystem: String, level: LogLevel, message: String) -> Unit = { _, _, _ -> },
) {
    val destinationRepository = DestinationRepository()

    private val _streamState = MutableStateFlow(StreamState.IDLE)
    val streamState: StateFlow<StreamState> = _streamState.asStateFlow()

    private val _statusMessage = MutableStateFlow("Ready to stream")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _streamingStats = MutableStateFlow(StreamingStats())
    val streamingStats: StateFlow<StreamingStats> = _streamingStats.asStateFlow()

    private val _isSourceSwitching = MutableStateFlow(false)
    val isSourceSwitching: StateFlow<Boolean> = _isSourceSwitching.asStateFlow()

    private val _videoSettings = MutableStateFlow(VideoSettings())
    val videoSettings: StateFlow<VideoSettings> = _videoSettings.asStateFlow()

    private val _audioSettings = MutableStateFlow(AudioSettings())
    val audioSettings: StateFlow<AudioSettings> = _audioSettings.asStateFlow()

    private val _streamMetadata = MutableStateFlow(StreamMetadata())
    val streamMetadata: StateFlow<StreamMetadata> = _streamMetadata.asStateFlow()

    private val _settingsLoaded = MutableStateFlow(false)
    val settingsLoaded: StateFlow<Boolean> = _settingsLoaded.asStateFlow()

    private var streamStartTimeMs: Long = 0
    private var providerEndpoints: Map<DestinationType, String> = emptyMap()
    private var settingsSnapshot = AppSettings()
    private val settingsSaveRequests = Channel<AppSettings>(Channel.CONFLATED)
    private var stopRequested = false
    private var idCounter = 0L

    init {
        if (settingsStore == null) {
            _settingsLoaded.value = true
        } else {
            scope.launch {
                applySettingsSnapshot(settingsStore.load())
                _settingsLoaded.value = true
                for (snapshot in settingsSaveRequests) {
                    settingsStore.save(snapshot)
                }
            }
        }
    }

    fun addDestination(
        name: String,
        url: String,
        key: String,
        colorHex: String = Destination.DEFAULT_COLOR_HEX,
    ): String? {
        if (_streamState.value.locksConfiguration) return CONFIGURATION_LOCKED_MESSAGE
        val error = RtmpValidator.validateDestination(url, key, name)
        if (error != null) return error

        val dest = Destination(
            id = generateId(),
            name = name.trim(),
            rtmpUrl = url.trim(),
            streamKey = key.trim(),
            colorHex = colorHex,
        )
        destinationRepository.addDestination(dest)
        onLog(Subsystems.STREAMER, LogLevel.INFO, "Destination added: ${dest.name}")
        return null
    }

    fun updateDestination(id: String, name: String, url: String, key: String, colorHex: String): String? {
        if (_streamState.value.locksConfiguration) return CONFIGURATION_LOCKED_MESSAGE
        val error = RtmpValidator.validateDestination(url, key, name)
        if (error != null) return error

        val existing = destinationRepository.getById(id) ?: return "Destination not found"
        destinationRepository.updateDestination(
            existing.copy(
                name = name.trim(),
                rtmpUrl = url.trim(),
                streamKey = key.trim(),
                colorHex = colorHex,
            ),
        )
        onLog(Subsystems.STREAMER, LogLevel.INFO, "Destination updated: ${name.trim()}")
        return null
    }

    fun removeDestination(id: String) {
        if (_streamState.value.locksConfiguration) return
        val dest = destinationRepository.getById(id)
        destinationRepository.removeDestination(id)
        onLog(Subsystems.STREAMER, LogLevel.INFO, "Destination removed: ${dest?.name ?: id}")
    }

    fun toggleDestination(id: String) {
        if (_streamState.value.locksConfiguration) return
        destinationRepository.toggleEnabled(id)
    }

    fun addProviderDestination(provider: StreamingProvider) {
        if (_streamState.value.locksConfiguration) return
        destinationRepository.addProviderDestination(provider)
    }

    fun removeProviderDestination(provider: StreamingProvider) {
        if (_streamState.value.locksConfiguration) return
        destinationRepository.removeProviderDestination(provider)
    }

    fun updateVideoSettings(settings: VideoSettings) {
        if (_streamState.value.locksConfiguration) return
        _videoSettings.value = settings
        persistSettings()
    }

    fun updateAudioSettings(settings: AudioSettings) {
        if (_streamState.value.locksConfiguration) return
        _audioSettings.value = settings
        persistSettings()
    }

    fun toggleMicrophone() {
        val current = _audioSettings.value
        updateAudioSettings(current.copy(enableMicrophone = !current.enableMicrophone))
    }

    fun toggleSystemAudio() {
        val current = _audioSettings.value
        updateAudioSettings(current.copy(enableSystemAudio = !current.enableSystemAudio))
    }

    fun commitLiveAudioSettings(settings: AudioSettings) {
        if (_streamState.value !in LIVE_STATES) return
        _audioSettings.value = settings
        persistSettings()
    }

    fun reportLiveAudioFailure(message: String) {
        if (_streamState.value in LIVE_STATES) {
            _statusMessage.value = message
        }
    }

    fun updateStreamMetadata(metadata: StreamMetadata) {
        if (_streamState.value.locksConfiguration) return
        _streamMetadata.value = metadata
        persistSettings()
    }

    fun validateForStreaming(): String? {
        if (!_settingsLoaded.value) return "Settings are still loading. Try again in a moment."
        val enabled = destinationRepository.getEnabledDestinations()
        if (enabled.isEmpty()) return "No enabled destinations. Add at least one destination."
        return null
    }

    fun beginPreparing(): Boolean {
        if (_streamState.value.locksConfiguration) return false
        _streamState.value = StreamState.PREPARING
        _statusMessage.value = "Preparing stream…"
        stopRequested = false
        return true
    }

    fun preparationFailed(message: String, isError: Boolean = true) {
        _streamState.value = if (isError) StreamState.ERROR else StreamState.IDLE
        _statusMessage.value = message
        _isSourceSwitching.value = false
        streamStartTimeMs = 0
        providerEndpoints = emptyMap()
    }

    fun setProviderEndpoints(endpoints: Map<DestinationType, String>) {
        providerEndpoints = endpoints
    }

    fun enabledManualDestinations(): List<Destination> =
        StreamEndpointPlanner.enabledManualDestinations(destinationRepository.destinations.value)

    fun enabledStreamEndpoints(): List<String> =
        StreamEndpointPlanner.enabledEndpoints(
            destinations = destinationRepository.destinations.value,
            providerEndpoints = providerEndpoints,
        )

    fun markStreamConnecting() {
        _streamState.value = StreamState.PREPARING
        _statusMessage.value = "Preparing stream…"
    }

    fun markStreamStarted() {
        streamStartTimeMs = clockMs()
    }

    fun resetStreamStartTime() {
        streamStartTimeMs = 0
    }

    fun markPaused(): Boolean {
        if (_streamState.value != StreamState.STREAMING) return false
        _streamState.value = StreamState.PAUSED
        _statusMessage.value = "Video hidden — audio remains live"
        return true
    }

    fun markResumed(): Boolean {
        if (_streamState.value != StreamState.PAUSED) return false
        _streamState.value = StreamState.STREAMING
        _statusMessage.value = "Live"
        return true
    }

    fun setSourceSwitching(switching: Boolean, statusMessage: String? = null) {
        _isSourceSwitching.value = switching
        if (statusMessage != null) {
            _statusMessage.value = statusMessage
        }
    }

    fun applyLiveVideoSourceSuccess(source: VideoSource) {
        if (_streamState.value !in LIVE_STATES) return
        _videoSettings.value = _videoSettings.value.copy(source = source)
        persistSettings()
        _statusMessage.value = if (_streamState.value == StreamState.PAUSED) {
            "Video hidden — ${source.displayName} selected"
        } else {
            "Live"
        }
    }

    fun setStatusMessage(message: String) {
        _statusMessage.value = message
    }

    fun markStoppedByUser() {
        stopRequested = true
        _streamState.value = StreamState.STOPPED
        _statusMessage.value = "Stream stopped"
        _isSourceSwitching.value = false
        _streamingStats.value = StreamingStats()
        streamStartTimeMs = 0
        providerEndpoints = emptyMap()
    }

    fun onConnectionStarted() {
        if (stopRequested) return
        _streamState.value = StreamState.PREPARING
        _statusMessage.value = "Connecting…"
    }

    fun onConnectionSuccess() {
        if (stopRequested) return
        if (_streamState.value != StreamState.PAUSED) {
            _streamState.value = StreamState.STREAMING
            _statusMessage.value = "Live"
        }
    }

    fun onNewBitrate(bitrate: Long) {
        if (stopRequested) return
        val elapsed = if (streamStartTimeMs > 0) {
            ((clockMs() - streamStartTimeMs) / 1000).coerceAtLeast(0)
        } else {
            0L
        }
        _streamingStats.value = _streamingStats.value.copy(
            currentBitrate = bitrate,
            elapsedSeconds = elapsed,
        )
    }

    fun onConnectionFailed(reason: String) {
        if (stopRequested) return
        _streamState.value = StreamState.ERROR
        _statusMessage.value = "Connection failed: $reason"
    }

    fun onDisconnect() {
        if (stopRequested) {
            _streamState.value = StreamState.STOPPED
            _statusMessage.value = "Stream stopped"
            return
        }
        _streamState.value = StreamState.STOPPED
        _statusMessage.value = "Disconnected"
        _streamingStats.value = StreamingStats()
    }

    fun onAuthError() {
        if (stopRequested) return
        _streamState.value = StreamState.ERROR
        _statusMessage.value = "Authentication failed"
    }

    fun onAuthSuccess() {
        if (stopRequested) return
        _statusMessage.value = "Authenticated"
    }

    private fun applySettingsSnapshot(settings: AppSettings) {
        settingsSnapshot = settings
        _videoSettings.value = settings.videoSettings
        _audioSettings.value = settings.audioSettings
        _streamMetadata.value = settings.streamMetadata
    }

    private fun persistSettings() {
        val snapshot = settingsSnapshot.copy(
            videoSettings = _videoSettings.value,
            audioSettings = _audioSettings.value,
            streamMetadata = _streamMetadata.value,
        )
        settingsSnapshot = snapshot
        if (settingsStore != null) settingsSaveRequests.trySend(snapshot)
    }

    private fun generateId(): String = "dest-${clockMs()}-${idCounter++}"

    companion object {
        const val CONFIGURATION_LOCKED_MESSAGE = "Stop streaming to change setup."
        private val LIVE_STATES = setOf(StreamState.STREAMING, StreamState.PAUSED)
    }
}
