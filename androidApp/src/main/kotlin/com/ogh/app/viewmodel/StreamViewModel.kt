package org.aossie.ogh.viewmodel

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ogh.shared.data.DestinationRepository
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.Destination
import com.ogh.shared.domain.DestinationType
import com.ogh.shared.domain.LogLevel
import com.ogh.shared.domain.StreamMetadata
import com.ogh.shared.domain.StreamSessionCoordinator
import com.ogh.shared.domain.StreamState
import com.ogh.shared.domain.StreamingProvider
import com.ogh.shared.domain.StreamingStats
import com.ogh.shared.domain.Subsystems
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import com.pedro.common.ConnectChecker
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.aossie.ogh.ScreenCaptureService
import org.aossie.ogh.data.AppSettingsStore

/**
 * ViewModel managing streaming UI state and service coordination.
 *
 * Bridges the Compose UI layer with [ScreenCaptureService] while delegating
 * shared destination, settings, validation, and session state to [StreamSessionCoordinator].
 */
class StreamViewModel(
    settingsStore: AppSettingsStore? = null,
) : ViewModel(), ConnectChecker {

    private val coordinator = StreamSessionCoordinator(
        scope = viewModelScope,
        settingsStore = settingsStore,
        clockMs = System::currentTimeMillis,
        onLog = ::log,
    )

    // --- Destination Management ---
    val destinationRepository: DestinationRepository
        get() = coordinator.destinationRepository

    // --- Stream State ---
    val streamState: StateFlow<StreamState> = coordinator.streamState
    val statusMessage: StateFlow<String> = coordinator.statusMessage
    val streamingStats: StateFlow<StreamingStats> = coordinator.streamingStats
    val isSourceSwitching: StateFlow<Boolean> = coordinator.isSourceSwitching

    // --- Settings ---
    val videoSettings: StateFlow<VideoSettings> = coordinator.videoSettings
    val audioSettings: StateFlow<AudioSettings> = coordinator.audioSettings
    val streamMetadata: StateFlow<StreamMetadata> = coordinator.streamMetadata
    val settingsLoaded: StateFlow<Boolean> = coordinator.settingsLoaded

    // --- Destination CRUD ---

    /** Adds a new destination after validation. Returns error message or null on success. */
    fun addDestination(
        name: String,
        url: String,
        key: String,
        colorHex: String = Destination.DEFAULT_COLOR_HEX,
    ): String? = coordinator.addDestination(name, url, key, colorHex)

    /** Updates an existing destination. Returns error message or null on success. */
    fun updateDestination(id: String, name: String, url: String, key: String, colorHex: String): String? =
        coordinator.updateDestination(id, name, url, key, colorHex)

    /** Removes a destination by ID. */
    fun removeDestination(id: String) = coordinator.removeDestination(id)

    /** Toggles enabled/disabled state of a destination. */
    fun toggleDestination(id: String) = coordinator.toggleDestination(id)

    /** Adds the one destination owned by a newly connected provider account. */
    fun addProviderDestination(provider: StreamingProvider) =
        coordinator.addProviderDestination(provider)

    /** Removes a provider destination after its account is disconnected. */
    fun removeProviderDestination(provider: StreamingProvider) =
        coordinator.removeProviderDestination(provider)

    // --- Settings Updates ---

    fun updateVideoSettings(settings: VideoSettings) = coordinator.updateVideoSettings(settings)

    fun updateAudioSettings(settings: AudioSettings) = coordinator.updateAudioSettings(settings)

    fun toggleMicrophone() = coordinator.toggleMicrophone()

    fun toggleSystemAudio() = coordinator.toggleSystemAudio()

    fun commitLiveAudioSettings(settings: AudioSettings) = coordinator.commitLiveAudioSettings(settings)

    fun reportLiveAudioFailure(message: String) = coordinator.reportLiveAudioFailure(message)

    /** Updates global metadata used for every supported provider broadcast. */
    fun updateStreamMetadata(metadata: StreamMetadata) = coordinator.updateStreamMetadata(metadata)

    // --- Streaming ---

    /**
     * Validates that streaming can begin.
     *
     * @return null if valid, or an error message.
     */
    fun validateForStreaming(): String? = coordinator.validateForStreaming()

    /** Enters a deterministic busy state before any provider or permission work begins. */
    fun beginPreparing(): Boolean = coordinator.beginPreparing()

    /** Returns to an actionable state when preparation is cancelled or fails. */
    fun preparationFailed(message: String, isError: Boolean = true) =
        coordinator.preparationFailed(message, isError)

    /** Supplies short-lived provider ingest endpoints resolved immediately before capture. */
    fun setProviderEndpoints(endpoints: Map<DestinationType, String>) =
        coordinator.setProviderEndpoints(endpoints)

    /**
     * Called after the user grants screen capture permission.
     * Prepares the service and starts streaming to all enabled destinations.
     *
     * Ignored unless [beginPreparing] accepted a Go Live request, so a stray
     * permission result can never start capture or publishing on its own.
     */
    fun startPreparedStream(resultCode: Int? = null, data: Intent? = null) {
        if (streamState.value != StreamState.PREPARING) {
            log(Subsystems.STREAMER, LogLevel.WARNING, "Ignored stream start without a Go Live request")
            return
        }
        val service = ScreenCaptureService.instance ?: run {
            coordinator.preparationFailed("Service not available")
            log(Subsystems.SERVICE, LogLevel.ERROR, "ScreenCaptureService instance is null")
            return
        }

        coordinator.markStreamConnecting()
        log(Subsystems.CAPTURE, LogLevel.INFO, "Capture permissions granted; preparing stream")

        service.connectionCallback = this

        val endpoints = enabledStreamEndpoints()
        if (endpoints.isEmpty()) {
            coordinator.preparationFailed("No stream endpoints are available")
            service.abortPreparation()
            return
        }

        // RootEncoder's MultiStream creates one RTMP client per enabled destination.
        service.configureDestinations(endpoints.size)
        val prepared = service.prepareStream(
            resultCode,
            data,
            videoSettings.value,
            audioSettings.value,
        )
        if (!prepared) {
            coordinator.preparationFailed("Failed to prepare capture source")
            log(Subsystems.ENCODER, LogLevel.ERROR, "Failed to prepare stream encoders")
            service.abortPreparation()
            return
        }

        log(
            Subsystems.RTMP,
            LogLevel.INFO,
            "Starting stream to ${endpoints.size} enabled destination(s)",
        )
        coordinator.markStreamStarted()

        if (!service.startStreams(endpoints)) {
            coordinator.resetStreamStartTime()
            preparationFailed("Failed to start all stream destinations")
            service.abortPreparation()
        }
    }

    /** Keeps RTMP and audio live while replacing only the video. */
    fun pauseVideo() {
        if (streamState.value != StreamState.STREAMING) return
        if (ScreenCaptureService.instance?.pauseVideo() == true) {
            coordinator.markPaused()
            log(Subsystems.CAPTURE, LogLevel.INFO, "Video replaced with pause image")
        } else {
            coordinator.setStatusMessage("Could not hide video")
        }
    }

    /** Restores the configured screen or camera source without reconnecting RTMP. */
    fun resumeVideo() {
        if (streamState.value != StreamState.PAUSED) return
        if (ScreenCaptureService.instance?.resumeVideo() == true) {
            coordinator.markResumed()
            log(Subsystems.CAPTURE, LogLevel.INFO, "Live video restored")
        } else {
            coordinator.setStatusMessage("Could not restore video")
        }
    }

    /** Switches the active full-frame source without reconnecting RTMP outputs. */
    fun switchLiveVideoSource(
        source: VideoSource,
        resultCode: Int? = null,
        data: Intent? = null,
    ) {
        if (streamState.value !in setOf(StreamState.STREAMING, StreamState.PAUSED)) return
        if (isSourceSwitching.value || source == videoSettings.value.source) return
        val service = ScreenCaptureService.instance ?: run {
            coordinator.setStatusMessage("Streaming service is unavailable")
            return
        }

        coordinator.setSourceSwitching(true, "Switching to ${source.displayName}…")
        viewModelScope.launch {
            try {
                val switched = withContext(Dispatchers.IO) {
                    service.switchVideoSource(source, resultCode, data)
                }
                if (streamState.value in setOf(StreamState.STREAMING, StreamState.PAUSED)) {
                    if (switched) {
                        coordinator.applyLiveVideoSourceSuccess(source)
                        log(Subsystems.CAPTURE, LogLevel.INFO, "Live video source changed")
                    } else {
                        coordinator.setStatusMessage("Could not switch video source")
                    }
                }
            } finally {
                coordinator.setSourceSwitching(false)
            }
        }
    }

    internal fun enabledManualDestinations(): List<Destination> = coordinator.enabledManualDestinations()

    internal fun enabledStreamEndpoints(): List<String> = coordinator.enabledStreamEndpoints()

    /** Stops the active stream. */
    fun stopStreaming() {
        ScreenCaptureService.instance?.finishSession()
        coordinator.markStoppedByUser()
        log(Subsystems.STREAMER, LogLevel.INFO, "Stream stopped by user")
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
        coordinator.onConnectionStarted()
        log(Subsystems.RTMP, LogLevel.INFO, "Connection started")
    }

    override fun onConnectionSuccess() {
        coordinator.onConnectionSuccess()
        log(Subsystems.RTMP, LogLevel.INFO, "Connection successful — stream is live")
    }

    override fun onNewBitrate(bitrate: Long) = coordinator.onNewBitrate(bitrate)

    override fun onConnectionFailed(reason: String) {
        coordinator.onConnectionFailed(reason)
        log(Subsystems.RTMP, LogLevel.ERROR, "Connection failed: $reason")
    }

    override fun onDisconnect() {
        val wasUserStop = streamState.value == StreamState.STOPPED
        coordinator.onDisconnect()
        if (!wasUserStop && streamState.value == StreamState.STOPPED) {
            log(Subsystems.RTMP, LogLevel.WARNING, "Disconnected from server")
        }
    }

    override fun onAuthError() {
        coordinator.onAuthError()
        log(Subsystems.RTMP, LogLevel.ERROR, "Authentication error")
    }

    override fun onAuthSuccess() {
        coordinator.onAuthSuccess()
        log(Subsystems.RTMP, LogLevel.INFO, "Authentication successful")
    }

    private companion object {
        val LOGGER: Logger = Logger.getLogger(StreamViewModel::class.java.name)
    }
}
