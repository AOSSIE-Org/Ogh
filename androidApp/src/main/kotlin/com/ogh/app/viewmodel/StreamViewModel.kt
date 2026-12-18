package org.aossie.ogh.viewmodel

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pedro.common.ConnectChecker
import org.aossie.ogh.LocalRecordingListener
import org.aossie.ogh.ScreenCaptureService
import org.aossie.ogh.data.AppSettingsStore
import com.ogh.shared.data.DestinationRepository
import com.ogh.shared.domain.AppSettings
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.Destination
import com.ogh.shared.domain.DestinationConnectionStatus
import com.ogh.shared.domain.DestinationType
import com.ogh.shared.domain.LogLevel
import com.ogh.shared.domain.PlannedEndpoint
import com.ogh.shared.domain.RecordingPolicy
import com.ogh.shared.domain.RecordingState
import com.ogh.shared.domain.StreamState
import com.ogh.shared.domain.StreamMetadata
import com.ogh.shared.domain.StreamEndpointPlanner
import com.ogh.shared.domain.StreamingStats
import com.ogh.shared.domain.StreamingProvider
import com.ogh.shared.domain.Subsystems
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import com.ogh.shared.validation.RtmpValidator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.logging.Level
import java.util.logging.Logger

/**
 * ViewModel managing streaming UI state and service coordination.
 *
 * Bridges the Compose UI layer with the [ScreenCaptureService].
 * Owns all mutable state and exposes it as observable [StateFlow]s.
 *
 * Supports multi-destination streaming via [DestinationRepository].
 */
class StreamViewModel(
    private val settingsStore: AppSettingsStore? = null,
    private val pauseCaptureVideo: () -> Boolean = {
        ScreenCaptureService.instance?.pauseVideo() == true
    },
    private val resumeCaptureVideo: () -> Boolean = {
        ScreenCaptureService.instance?.resumeVideo() == true
    },
    private val queryCaptureVideoPaused: () -> Boolean? = {
        ScreenCaptureService.instance?.currentSessionSnapshot()?.isVideoPaused
    },
) : ViewModel(), ConnectChecker, LocalRecordingListener {

    // --- Destination Management ---
    val destinationRepository = DestinationRepository()

    // --- Stream State ---
    private val _streamState = MutableStateFlow(StreamState.IDLE)
    val streamState: StateFlow<StreamState> = _streamState.asStateFlow()

    private val _recordingState = MutableStateFlow(RecordingState.IDLE)
    val recordingState: StateFlow<RecordingState> = _recordingState.asStateFlow()

    private val _recordingElapsedSeconds = MutableStateFlow(0L)
    val recordingElapsedSeconds: StateFlow<Long> = _recordingElapsedSeconds.asStateFlow()

    private val _isVideoPaused = MutableStateFlow(false)
    val isVideoPaused: StateFlow<Boolean> = _isVideoPaused.asStateFlow()

    private val _statusMessage = MutableStateFlow("Ready to stream")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _streamingStats = MutableStateFlow(StreamingStats())
    val streamingStats: StateFlow<StreamingStats> = _streamingStats.asStateFlow()

    private val _isSourceSwitching = MutableStateFlow(false)
    val isSourceSwitching: StateFlow<Boolean> = _isSourceSwitching.asStateFlow()

    /** RTMP state of each destination in the current session, keyed by destination ID. */
    private val _destinationStatuses = MutableStateFlow<Map<String, DestinationConnectionStatus>>(emptyMap())
    val destinationStatuses: StateFlow<Map<String, DestinationConnectionStatus>> =
        _destinationStatuses.asStateFlow()

    // --- Settings ---
    private val _videoSettings = MutableStateFlow(VideoSettings())
    val videoSettings: StateFlow<VideoSettings> = _videoSettings.asStateFlow()

    private val _audioSettings = MutableStateFlow(AudioSettings())
    val audioSettings: StateFlow<AudioSettings> = _audioSettings.asStateFlow()

    private val _streamMetadata = MutableStateFlow(StreamMetadata())
    val streamMetadata: StateFlow<StreamMetadata> = _streamMetadata.asStateFlow()

    private val _settingsLoaded = MutableStateFlow(false)
    val settingsLoaded: StateFlow<Boolean> = _settingsLoaded.asStateFlow()

    private var streamStartTimeMs: Long = 0
    private var recordingStartTimeMs: Long = 0
    private var recordingTickerJob: Job? = null
    private var providerEndpoints: Map<DestinationType, String> = emptyMap()
    private var settingsSnapshot = AppSettings()
    private val settingsSaveRequests = Channel<AppSettings>(Channel.CONFLATED)
    private var stopRequested = false
    private var destinationsRestored = false

    init {
        if (settingsStore == null) {
            _settingsLoaded.value = true
        } else {
            viewModelScope.launch {
                applySettingsSnapshot(settingsStore.load())
                _settingsLoaded.value = true
                for (snapshot in settingsSaveRequests) {
                    settingsStore.save(snapshot)
                }
            }
        }
    }

    // --- Destination CRUD ---

    private fun isConfigurationLocked(): Boolean =
        RecordingPolicy.locksConfiguration(_streamState.value, _recordingState.value)

    private fun isRecordingSessionActive(): Boolean =
        _recordingState.value == RecordingState.STARTING ||
            _recordingState.value == RecordingState.RECORDING

    private fun isCaptureSessionLive(): Boolean =
        _streamState.value in setOf(StreamState.STREAMING, StreamState.PAUSED) ||
            isRecordingSessionActive()

    /** Adds a new destination after validation. Returns error message or null on success. */
    fun addDestination(
        name: String,
        url: String,
        key: String,
        colorHex: String = Destination.DEFAULT_COLOR_HEX,
    ): String? {
        if (isConfigurationLocked()) return CONFIGURATION_LOCKED_MESSAGE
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
        log(Subsystems.STREAMER, LogLevel.INFO, "Destination added: ${dest.name}")
        return null
    }

    /** Updates an existing destination. Returns error message or null on success. */
    fun updateDestination(id: String, name: String, url: String, key: String, colorHex: String): String? {
        if (isConfigurationLocked()) return CONFIGURATION_LOCKED_MESSAGE
        val error = RtmpValidator.validateDestination(url, key, name)
        if (error != null) return error

        val existing = destinationRepository.getById(id) ?: return "Destination not found"
        destinationRepository.updateDestination(
            existing.copy(
                name = name.trim(),
                rtmpUrl = url.trim(),
                streamKey = key.trim(),
                colorHex = colorHex,
            )
        )
        log(Subsystems.STREAMER, LogLevel.INFO, "Destination updated: ${name.trim()}")
        return null
    }

    /** Removes a destination by ID. */
    fun removeDestination(id: String) {
        if (isConfigurationLocked()) return
        val dest = destinationRepository.getById(id)
        destinationRepository.removeDestination(id)
        log(Subsystems.STREAMER, LogLevel.INFO, "Destination removed: ${dest?.name ?: id}")
    }

    /** Toggles enabled/disabled state of a destination. */
    fun toggleDestination(id: String) {
        if (isConfigurationLocked()) return
        destinationRepository.toggleEnabled(id)
    }

    /**
     * Restores persisted manual destinations and connected provider destinations on initial
     * startup, while preserving the retained destination list across activity recreation
     * during an active session or recording.
     */
    fun restoreDestinationsIfNeeded(
        manualDestinations: List<Destination>,
        connectedProviders: Set<StreamingProvider>,
    ) {
        if (!destinationsRestored) {
            destinationRepository.restoreManualDestinations(manualDestinations)
            connectedProviders.forEach(destinationRepository::addProviderDestination)
            destinationsRestored = true
            return
        }
        if (!isConfigurationLocked()) {
            connectedProviders.forEach(destinationRepository::addProviderDestination)
        }
    }

    /** Adds the one destination owned by a newly connected provider account. */
    fun addProviderDestination(provider: StreamingProvider) {
        if (isConfigurationLocked()) return
        destinationRepository.addProviderDestination(provider)
    }

    /** Removes a provider destination after its account is disconnected. */
    fun removeProviderDestination(provider: StreamingProvider) {
        if (isConfigurationLocked()) return
        destinationRepository.removeProviderDestination(provider)
    }

    // --- Settings Updates ---

    fun updateVideoSettings(settings: VideoSettings) {
        if (isConfigurationLocked()) return
        _videoSettings.value = settings
        persistSettings()
    }

    fun updateAudioSettings(settings: AudioSettings) {
        if (isConfigurationLocked()) return
        _audioSettings.value = settings
        persistSettings()
    }

    fun toggleMicrophone() {
        val current = _audioSettings.value
        updateAudioSettings(
            current.copy(
                enableMicrophone = !current.enableMicrophone,
            ),
        )
    }

    fun toggleSystemAudio() {
        val current = _audioSettings.value
        updateAudioSettings(
            current.copy(
                enableSystemAudio = !current.enableSystemAudio,
            ),
        )
    }

    fun commitLiveAudioSettings(settings: AudioSettings) {
        if (!isCaptureSessionLive()) {
            return
        }

        _audioSettings.value = settings
        persistSettings()
    }

    fun reportLiveAudioFailure(message: String) {
        if (isCaptureSessionLive()) {
            _statusMessage.value = message
        }
    }

    /** Updates global metadata used for every supported provider broadcast. */
    fun updateStreamMetadata(metadata: StreamMetadata) {
        if (isConfigurationLocked()) return
        _streamMetadata.value = metadata
        persistSettings()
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

    // --- Streaming ---

    /**
     * Validates that streaming can begin.
     *
     * @return null if valid, or an error message.
     */
    fun validateForStreaming(): String? {
        if (!_settingsLoaded.value) return "Settings are still loading. Try again in a moment."
        val enabled = destinationRepository.getEnabledDestinations()
        if (enabled.isEmpty()) return "No enabled destinations. Add at least one destination."
        return null
    }

    /** Enters a deterministic busy state before any provider or permission work begins. */
    fun beginPreparing(): Boolean {
        if (_streamState.value.locksConfiguration ||
            _recordingState.value == RecordingState.PREPARING ||
            _recordingState.value == RecordingState.SAVING
        ) {
            return false
        }
        _streamState.value = StreamState.PREPARING
        _statusMessage.value = "Preparing stream…"
        _destinationStatuses.value = emptyMap()
        stopRequested = false
        return true
    }

    /** Returns to an actionable state when preparation is cancelled or fails. */
    fun preparationFailed(message: String, isError: Boolean = true) {
        _streamState.value = if (isError) StreamState.ERROR else StreamState.IDLE
        _statusMessage.value = message
        _isSourceSwitching.value = false
        _destinationStatuses.value = emptyMap()
        providerEndpoints = emptyMap()
    }

    /** Supplies short-lived provider ingest endpoints resolved immediately before capture. */
    fun setProviderEndpoints(endpoints: Map<DestinationType, String>) {
        providerEndpoints = endpoints
    }

    /**
     * Called after the user grants screen capture permission.
     * Prepares the service and starts streaming to all enabled destinations.
     *
     * Ignored unless [beginPreparing] accepted a Go Live request, so a stray
     * permission result can never start capture or publishing on its own.
     */
    fun startPreparedStream(resultCode: Int? = null, data: Intent? = null) {
        if (_streamState.value != StreamState.PREPARING) {
            log(Subsystems.STREAMER, LogLevel.WARNING, "Ignored stream start without a Go Live request")
            return
        }
        val service = ScreenCaptureService.instance ?: run {
            _streamState.value = StreamState.ERROR
            _statusMessage.value = "Service not available"
            log(Subsystems.SERVICE, LogLevel.ERROR, "ScreenCaptureService instance is null")
            return
        }

        _streamState.value = StreamState.PREPARING
        _statusMessage.value = "Preparing stream…"
        log(Subsystems.CAPTURE, LogLevel.INFO, "Capture permissions granted; preparing stream")

        service.connectionCallback = this

        val targets = enabledStreamTargets()
        val endpoints = targets.map(PlannedEndpoint::endpoint)
        if (endpoints.isEmpty()) {
            _streamState.value = StreamState.ERROR
            _statusMessage.value = "No stream endpoints are available"
            service.abortPreparation()
            return
        }

        // RootEncoder's MultiStream creates one RTMP client per enabled destination.
        if (!service.configureDestinations(endpoints.size)) {
            preparationFailed("Stop recording before restarting stream")
            return
        }
        val prepared = service.prepareStream(
            resultCode,
            data,
            _videoSettings.value,
            _audioSettings.value,
        )
        if (!prepared) {
            _streamState.value = StreamState.ERROR
            _statusMessage.value = "Failed to prepare capture source"
            log(Subsystems.ENCODER, LogLevel.ERROR, "Failed to prepare stream encoders")
            service.abortPreparation()
            return
        }
        _isVideoPaused.value = service.currentSessionSnapshot().isVideoPaused

        log(
            Subsystems.RTMP,
            LogLevel.INFO,
            "Starting stream to ${endpoints.size} enabled destination(s)",
        )
        streamStartTimeMs = System.currentTimeMillis()

        service.bindDestinationStatusListener(
            destinationStatusListenerFor(targets.map(PlannedEndpoint::destinationId)),
        )

        if (!service.startStreams(endpoints)) {
            streamStartTimeMs = 0

            preparationFailed(
                "Failed to start all stream destinations",
            )

            service.abortPreparation()
        }
    }

    /** Keeps capture and audio live while replacing only the video with a pause slate. */
    fun pauseVideo() {
        if (!isCaptureSessionLive() || _isVideoPaused.value) return
        if (pauseCaptureVideo()) {
            _isVideoPaused.value = true
            if (_streamState.value == StreamState.STREAMING) {
                _streamState.value = StreamState.PAUSED
                _statusMessage.value = "Video hidden — audio remains live"
            } else {
                _statusMessage.value = "Video hidden — recording"
            }
            log(Subsystems.CAPTURE, LogLevel.INFO, "Video replaced with pause image")
        } else {
            _statusMessage.value = "Could not hide video"
        }
    }

    /** Restores the configured screen or camera source without reconnecting RTMP. */
    fun resumeVideo() {
        if (!isCaptureSessionLive() || !_isVideoPaused.value) return
        if (resumeCaptureVideo()) {
            _isVideoPaused.value = false
            if (_streamState.value == StreamState.PAUSED) {
                _streamState.value = StreamState.STREAMING
                _statusMessage.value = "Live"
            } else {
                _statusMessage.value = if (_streamState.value == StreamState.STREAMING) "Live" else "Recording"
            }
            log(Subsystems.CAPTURE, LogLevel.INFO, "Live video restored")
        } else {
            _statusMessage.value = "Could not restore video"
        }
    }

    /** Switches the active full-frame source without reconnecting RTMP outputs. */
    fun switchLiveVideoSource(
        source: VideoSource,
        resultCode: Int? = null,
        data: Intent? = null,
    ) {
        if (!isCaptureSessionLive()) return
        if (_isSourceSwitching.value || source == _videoSettings.value.source) return
        val service = ScreenCaptureService.instance ?: run {
            _statusMessage.value = "Streaming service is unavailable"
            return
        }

        _isSourceSwitching.value = true
        _statusMessage.value = "Switching to ${source.displayName}…"
        viewModelScope.launch {
            try {
                val switched = withContext(Dispatchers.IO) {
                    service.switchVideoSource(source, resultCode, data)
                }
                if (isCaptureSessionLive()) {
                    if (switched) {
                        _videoSettings.value = _videoSettings.value.copy(source = source)
                        persistSettings()
                        _statusMessage.value = when {
                            _isVideoPaused.value || _streamState.value == StreamState.PAUSED ->
                                "Video hidden — ${source.displayName} selected"
                            _streamState.value == StreamState.STREAMING -> "Live"
                            else -> "Recording"
                        }
                        log(Subsystems.CAPTURE, LogLevel.INFO, "Live video source changed")
                    } else {
                        _statusMessage.value = "Could not switch video source"
                    }
                }
            } finally {
                _isSourceSwitching.value = false
            }
        }
    }

    fun validateForRecording(): String? {
        if (!_settingsLoaded.value) return "Settings are still loading. Try again in a moment."
        return null
    }

    fun beginPreparingRecording(): Boolean {
        if (_recordingState.value.isActive || _streamState.value == StreamState.PREPARING) return false
        _recordingState.value = RecordingState.PREPARING
        if (!_streamState.value.locksConfiguration) {
            _statusMessage.value = "Preparing recording…"
        }
        return true
    }

    fun recordingPreparationFailed(message: String, isError: Boolean = true) {
        stopRecordingTicker()
        recordingStartTimeMs = 0L
        _recordingElapsedSeconds.value = 0L
        _recordingState.value = if (isError) RecordingState.ERROR else RecordingState.IDLE
        if (!_streamState.value.locksConfiguration) {
            _isVideoPaused.value = false
        }
        _statusMessage.value = message
    }

    fun startPreparedRecording(resultCode: Int? = null, data: Intent? = null) {
        if (_recordingState.value != RecordingState.PREPARING) {
            log(Subsystems.STREAMER, LogLevel.WARNING, "Ignored recording start without a Record request")
            return
        }
        val service = ScreenCaptureService.instance ?: run {
            recordingPreparationFailed("Service not available")
            return
        }
        service.recordingCallback = this
        val error = service.startLocalRecording(
            resultCode = resultCode,
            data = data,
            videoSettings = _videoSettings.value,
            audioSettings = _audioSettings.value,
            enabledDestinationCount = destinationRepository.getEnabledDestinations().size.coerceAtLeast(1),
        )
        if (error != null) {
            recordingPreparationFailed(error)
            return
        }
        recordingStartTimeMs = 0L
        _recordingElapsedSeconds.value = 0L
        _recordingState.value = RecordingState.STARTING
        if (!_streamState.value.locksConfiguration) {
            _statusMessage.value = "Starting recording…"
        }
    }

    fun stopRecording() {
        stopRecordingTicker()
        recordingStartTimeMs = 0L
        _recordingElapsedSeconds.value = 0L
        val service = ScreenCaptureService.instance
        if (service == null) {
            _recordingState.value = RecordingState.STOPPED
            if (!_streamState.value.locksConfiguration) {
                _isVideoPaused.value = false
                _statusMessage.value = "Recording stopped"
            }
            return
        }
        _recordingState.value = RecordingState.SAVING
        if (!_streamState.value.locksConfiguration) {
            _isVideoPaused.value = false
            _statusMessage.value = "Saving recording…"
        }
        service.stopLocalRecording()
    }

    override fun onRecordingStarted(notice: String?) {
        if (_recordingState.value == RecordingState.SAVING) return
        if (_recordingState.value != RecordingState.RECORDING) {
            recordingStartTimeMs = System.currentTimeMillis()
            _recordingElapsedSeconds.value = 0L
            _recordingState.value = RecordingState.RECORDING
            startRecordingTicker()
        }
        if (notice != null) {
            _statusMessage.value = if (_streamState.value.locksConfiguration) {
                "Live — $notice"
            } else {
                notice
            }
        } else if (!_streamState.value.locksConfiguration) {
            _statusMessage.value = if (_isVideoPaused.value) "Video hidden — recording" else "Recording"
        }
    }

    override fun onRecordingStopped(saved: Boolean, message: String?) {
        stopRecordingTicker()
        recordingStartTimeMs = 0L
        _recordingElapsedSeconds.value = 0L
        _recordingState.value = RecordingState.STOPPED
        if (!_streamState.value.locksConfiguration) {
            _isVideoPaused.value = false
            _statusMessage.value = message ?: if (saved) "Recording saved" else "Recording stopped"
        } else {
            val localOutcome = message ?: if (saved) "recording saved" else "recording discarded"
            _statusMessage.value = when (_streamState.value) {
                StreamState.PAUSED -> "Video hidden — $localOutcome"
                StreamState.PREPARING -> "Preparing stream — $localOutcome"
                else -> "Live — $localOutcome"
            }
        }
    }

    override fun onRecordingError(message: String, partialSaved: Boolean) {
        stopRecordingTicker()
        recordingStartTimeMs = 0L
        _recordingElapsedSeconds.value = 0L
        _recordingState.value = RecordingState.ERROR
        if (!_streamState.value.locksConfiguration) {
            _isVideoPaused.value = false
        }
        _statusMessage.value = message
    }

    fun syncFromService(snapshot: ScreenCaptureService.SessionSnapshot) {
        if (snapshot.isStreaming && _streamState.value !in setOf(StreamState.PREPARING, StreamState.STREAMING, StreamState.PAUSED)) {
            _isVideoPaused.value = snapshot.isVideoPaused
            _streamState.value = if (snapshot.isVideoPaused) StreamState.PAUSED else StreamState.STREAMING
            _statusMessage.value = if (snapshot.isVideoPaused) "Video hidden — audio remains live" else "Live"
        }
        when (snapshot.recordingState) {
            RecordingState.STARTING -> if (_recordingState.value != RecordingState.STARTING && _recordingState.value != RecordingState.SAVING) {
                stopRecordingTicker()
                recordingStartTimeMs = 0L
                _recordingElapsedSeconds.value = 0L
                _recordingState.value = RecordingState.STARTING
                _isVideoPaused.value = snapshot.isVideoPaused
                if (!_streamState.value.locksConfiguration) {
                    _statusMessage.value = if (snapshot.isVideoPaused) "Video hidden — recording" else "Starting recording…"
                }
            }
            RecordingState.RECORDING -> {
                val elapsedStart = snapshot.recordingStartedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis()
                recordingStartTimeMs = elapsedStart
                _recordingElapsedSeconds.value = ((System.currentTimeMillis() - elapsedStart) / 1000L).coerceAtLeast(0L)
                _recordingState.value = RecordingState.RECORDING
                _isVideoPaused.value = snapshot.isVideoPaused
                startRecordingTicker()
                if (snapshot.recordingNotice != null) {
                    _statusMessage.value = if (_streamState.value.locksConfiguration) {
                        "Live — ${snapshot.recordingNotice}"
                    } else {
                        snapshot.recordingNotice
                    }
                } else if (!_streamState.value.locksConfiguration) {
                    _statusMessage.value = if (snapshot.isVideoPaused) "Video hidden — recording" else "Recording"
                }
            }
            RecordingState.SAVING -> if (_recordingState.value != RecordingState.SAVING) {
                stopRecordingTicker()
                recordingStartTimeMs = 0L
                _recordingElapsedSeconds.value = 0L
                _recordingState.value = RecordingState.SAVING
                if (!_streamState.value.locksConfiguration) {
                    _statusMessage.value = "Saving recording…"
                }
            }
            RecordingState.IDLE -> {
                if (_recordingState.value in setOf(RecordingState.STARTING, RecordingState.RECORDING, RecordingState.SAVING)) {
                    val outcome = snapshot.lastRecordingOutcome
                    when {
                        outcome == null -> onRecordingStopped(saved = false, message = null)
                        outcome.isError -> onRecordingError(
                            outcome.message ?: "Local recording failed",
                            outcome.partialSaved,
                        )
                        else -> onRecordingStopped(saved = outcome.saved, message = outcome.message)
                    }
                }
            }
            else -> Unit
        }
    }

    private fun startRecordingTicker() {
        recordingTickerJob?.cancel()
        recordingTickerJob = viewModelScope.launch {
            while (isActive && _recordingState.value == RecordingState.RECORDING) {
                if (recordingStartTimeMs > 0L) {
                    _recordingElapsedSeconds.value =
                        (System.currentTimeMillis() - recordingStartTimeMs) / 1000L
                }
                delay(1_000L)
            }
        }
    }

    private fun stopRecordingTicker() {
        recordingTickerJob?.cancel()
        recordingTickerJob = null
    }

    internal fun enabledManualDestinations(): List<Destination> =
        StreamEndpointPlanner.enabledManualDestinations(
            destinationRepository.destinations.value,
        )

    internal fun enabledStreamEndpoints(): List<String> =
        enabledStreamTargets().map(PlannedEndpoint::endpoint)

    private fun enabledStreamTargets(): List<PlannedEndpoint> =
        StreamEndpointPlanner.enabledTargets(
            destinations = destinationRepository.destinations.value,
            providerEndpoints = providerEndpoints,
        )

    /**
     * Starts this session's status map with every destination connecting and returns
     * the listener for its outputs. Output indexes follow endpoint order, so each
     * index maps back to its destination. The service only delivers reports from the
     * pipeline this listener is bound to.
     */
    internal fun destinationStatusListenerFor(
        destinationIds: List<String>,
    ): (index: Int, status: DestinationConnectionStatus) -> Unit {
        _destinationStatuses.value = destinationIds.associateWith { DestinationConnectionStatus.CONNECTING }
        return { index, status ->
            destinationIds.getOrNull(index)?.let { id -> updateDestinationStatus(id, status) }
        }
    }

    /** Called from RTMP threads; ignored once the session's status map has been cleared. */
    internal fun updateDestinationStatus(destinationId: String, status: DestinationConnectionStatus) {
        _destinationStatuses.update { current ->
            if (destinationId in current) current + (destinationId to status) else current
        }
    }

    /** Stops the active stream. */
    fun stopStreaming() {
        stopRequested = true
        ScreenCaptureService.instance?.stopStreamOnly()
        _streamState.value = StreamState.STOPPED
        if (!isRecordingSessionActive()) {
            _isVideoPaused.value = false
        }
        _statusMessage.value = inactiveStreamStatusMessage(defaultMessage = "Stream stopped")
        _isSourceSwitching.value = false
        _streamingStats.value = StreamingStats()
        _destinationStatuses.value = emptyMap()
        providerEndpoints = emptyMap()
        log(Subsystems.STREAMER, LogLevel.INFO, "Stream stopped by user")
    }

    private fun inactiveStreamStatusMessage(defaultMessage: String): String = when {
        isRecordingSessionActive() && _isVideoPaused.value ->
            "Video hidden — recording"
        _recordingState.value == RecordingState.RECORDING -> "Recording"
        _recordingState.value == RecordingState.STARTING -> "Starting recording…"
        _recordingState.value == RecordingState.SAVING -> "Saving recording…"
        else -> defaultMessage
    }

    // --- Logging ---

    private fun log(subsystem: String, level: LogLevel, message: String) {
        val taggedMessage = "[$subsystem] $message"
        LOGGER.log(
            when (level) {
                LogLevel.TRACE, LogLevel.DEBUG -> Level.FINE
                LogLevel.INFO -> Level.INFO
                LogLevel.WARNING -> Level.WARNING
                LogLevel.ERROR, LogLevel.FATAL -> Level.SEVERE
            },
            taggedMessage,
        )
    }

    // --- ConnectChecker callbacks ---

    override fun onConnectionStarted(url: String) {
        _streamState.value = StreamState.PREPARING
        _statusMessage.value = "Connecting…"
        log(Subsystems.RTMP, LogLevel.INFO, "Connection started")
    }

    override fun onConnectionSuccess() {
        val paused = queryCaptureVideoPaused() ?: (_isVideoPaused.value || _streamState.value == StreamState.PAUSED)
        if (paused) {
            _isVideoPaused.value = true
            _streamState.value = StreamState.PAUSED
            _statusMessage.value = "Video hidden — audio remains live"
        } else {
            _isVideoPaused.value = false
            _streamState.value = StreamState.STREAMING
            _statusMessage.value = "Live"
        }
        log(Subsystems.RTMP, LogLevel.INFO, "Connection successful — stream is live")
    }

    override fun onNewBitrate(bitrate: Long) {
        val elapsed = if (streamStartTimeMs > 0) {
            (System.currentTimeMillis() - streamStartTimeMs) / 1000
        } else 0

        _streamingStats.value = _streamingStats.value.copy(
            currentBitrate = bitrate,
            elapsedSeconds = elapsed,
        )
    }

    override fun onConnectionFailed(reason: String) {
        if (stopRequested) return
        _streamState.value = StreamState.ERROR
        if (!isRecordingSessionActive()) {
            _isVideoPaused.value = false
        }
        _statusMessage.value = "Connection failed: $reason"
        log(Subsystems.RTMP, LogLevel.ERROR, "Connection failed: $reason")
    }

    override fun onDisconnect() {
        if (!isRecordingSessionActive()) {
            _isVideoPaused.value = false
        }
        if (stopRequested) {
            _streamState.value = StreamState.STOPPED
            _statusMessage.value = inactiveStreamStatusMessage(defaultMessage = "Stream stopped")
            return
        }
        _streamState.value = StreamState.STOPPED
        _statusMessage.value = inactiveStreamStatusMessage(defaultMessage = "Disconnected")
        _streamingStats.value = StreamingStats()
        log(Subsystems.RTMP, LogLevel.WARNING, "Disconnected from server")
    }

    override fun onAuthError() {
        if (stopRequested) return
        _streamState.value = StreamState.ERROR
        if (!isRecordingSessionActive()) {
            _isVideoPaused.value = false
        }
        _statusMessage.value = "Authentication failed"
        log(Subsystems.RTMP, LogLevel.ERROR, "Authentication error")
    }

    override fun onAuthSuccess() {
        if (_streamState.value == StreamState.PREPARING && !_recordingState.value.isActive) {
            _statusMessage.value = "Authenticated"
        }
        log(Subsystems.RTMP, LogLevel.INFO, "Authentication successful")
    }

    // --- Utilities ---

    private var idCounter = 0L

    private fun generateId(): String = "dest-${System.currentTimeMillis()}-${idCounter++}"

    private companion object {
        const val CONFIGURATION_LOCKED_MESSAGE = "Stop streaming to change setup."
        val LOGGER: Logger = Logger.getLogger(StreamViewModel::class.java.name)
    }
}
