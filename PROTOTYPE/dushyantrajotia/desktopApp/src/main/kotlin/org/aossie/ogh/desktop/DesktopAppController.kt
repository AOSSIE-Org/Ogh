package org.aossie.ogh.desktop

import com.ogh.shared.chat.ChatTransport
import com.ogh.shared.chat.UnconfiguredChatTransport
import com.ogh.shared.chat.UnifiedChatController
import com.ogh.shared.data.AppSettingsStore
import com.ogh.shared.data.DestinationRepository
import com.ogh.shared.data.DestinationStore
import com.ogh.shared.domain.AppSettings
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.Destination
import com.ogh.shared.domain.PlatformCapabilities
import com.ogh.shared.domain.StreamEndpointPlanner
import com.ogh.shared.domain.StreamMetadata
import com.ogh.shared.domain.StreamState
import com.ogh.shared.domain.StreamingStats
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import com.ogh.shared.media.MediaBackendListener
import com.ogh.shared.media.MediaPermissionState
import com.ogh.shared.media.PlatformMediaBackend
import com.ogh.shared.media.UnsupportedMediaBackend
import com.ogh.shared.ui.navigation.NavTab
import com.ogh.shared.ui.navigation.OghNavigationState
import com.ogh.shared.ui.navigation.Screen
import com.ogh.shared.validation.RtmpValidator
import java.util.Properties
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.aossie.ogh.desktop.media.DesktopPreviewFrame
import org.aossie.ogh.desktop.media.DesktopPreviewMediaBackend

data class DesktopBuildInfo(
    val versionName: String,
    val repositoryUrl: String,
    val osDisplayName: String,
) {
    companion object {
        fun load(): DesktopBuildInfo {
            val props = Properties()
            DesktopBuildInfo::class.java.classLoader
                ?.getResourceAsStream("ogh-desktop.properties")
                ?.use(props::load)
            val osName = System.getProperty("os.name").orEmpty().ifBlank { "Desktop" }
            return DesktopBuildInfo(
                versionName = props.getProperty("versionName").orEmpty().ifBlank { "0.1.0" },
                repositoryUrl = props.getProperty("repositoryUrl").orEmpty(),
                osDisplayName = "$osName · Compose Multiplatform",
            )
        }
    }
}

/**
 * Coordinates desktop application lifecycle, settings/destination persistence, navigation,
 * capability gating, and the platform-native [PlatformMediaBackend].
 */
class DesktopAppController(
    private val settingsStore: AppSettingsStore = DesktopSettingsStore(),
    private val destinationStore: DestinationStore = DesktopDestinationStore(),
    private val mediaBackend: PlatformMediaBackend = UnsupportedMediaBackend(),
    mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    chatTransport: ChatTransport = UnconfiguredChatTransport(),
) : MediaBackendListener {

    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private val persistenceMutex = Mutex()
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    val chatController = UnifiedChatController(
        transport = chatTransport,
        scope = scope,
    )

    val destinationRepository = DestinationRepository()
    val capabilities: StateFlow<PlatformCapabilities> = mediaBackend.capabilities
    val previewFrame: StateFlow<DesktopPreviewFrame?> =
        (mediaBackend as? DesktopPreviewMediaBackend)?.previewFrame
            ?: MutableStateFlow<DesktopPreviewFrame?>(null).asStateFlow()

    private val _streamState = MutableStateFlow(StreamState.IDLE)
    val streamState: StateFlow<StreamState> = _streamState.asStateFlow()

    private val _statusMessage = MutableStateFlow("Ready")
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

    private val _settingsWarning = MutableStateFlow<String?>(null)
    val settingsWarning: StateFlow<String?> = _settingsWarning.asStateFlow()

    @Volatile
    private var canPersistSettings = false

    private val _navState = MutableStateFlow(OghNavigationState(currentScreen = Screen.SETTINGS))
    val navState: StateFlow<OghNavigationState> = _navState.asStateFlow()

    private var idCounter = 0L

    /** Loads persisted settings and restores session-safe destinations. */
    suspend fun initialize() {
        if (!started.compareAndSet(false, true)) return
        mediaBackend.setListener(this)

        val loadResult = runCatching { settingsStore.load() }
        val readFailed = loadResult.isFailure || (settingsStore as? DesktopSettingsStore)?.lastLoadFailed == true
        val loadedSettings = loadResult.getOrElse { error ->
            LOGGER.log(Level.WARNING, "Failed to load desktop settings; keeping existing file untouched", error)
            AppSettings()
        }
        canPersistSettings = !readFailed
        _settingsWarning.value = if (readFailed) {
            "Saved desktop settings could not be read; changes will not overwrite the existing file."
        } else {
            null
        }
        val caps = capabilities.value
        _videoSettings.value = loadedSettings.videoSettings
        _audioSettings.value = loadedSettings.audioSettings.copy(
            enableMicrophone = loadedSettings.audioSettings.enableMicrophone &&
                (!caps.supportsLiveStreaming || caps.microphoneAvailable),
            enableSystemAudio = loadedSettings.audioSettings.enableSystemAudio &&
                (!caps.supportsLiveStreaming || caps.systemAudioAvailable),
        )
        _streamMetadata.value = loadedSettings.streamMetadata

        destinationRepository.restoreManualDestinations(destinationStore.load())
        destinationRepository.onChanged = { updated ->
            destinationStore.save(updated)
            syncNavigationWithDestinations()
        }

        _settingsLoaded.value = true
        syncNavigationWithDestinations()
        if (!caps.supportsLiveStreaming) {
            _statusMessage.value = caps.unavailableStreamingReason
                ?: PlatformCapabilities.DESKTOP_CAPTURE_UNAVAILABLE
        }
        syncPreviewLifecycle()
    }

    /** Releases capture resources and flushes loaded non-secret settings on exit. */
    suspend fun shutdown() {
        if (!closed.compareAndSet(false, true)) return
        try {
            if (_streamState.value.locksConfiguration) {
                runCatching { mediaBackend.stopSession() }
                    .onFailure {
                        LOGGER.log(Level.WARNING, "Failed to stop desktop media session", it)
                    }
            }
            if (_settingsLoaded.value && canPersistSettings) {
                persistenceMutex.withLock {
                    runCatching { settingsStore.save(currentSettingsSnapshot()) }
                        .onFailure {
                            _settingsWarning.value = SETTINGS_SAVE_FAILED_MESSAGE
                            LOGGER.log(Level.WARNING, "Failed to flush desktop settings on exit", it)
                        }
                }
            }
        } finally {
            chatController.dispose()
            mediaBackend.setListener(null)
            mediaBackend.close()
            scope.cancel()
        }
    }

    // --- Navigation ---

    fun selectTab(tab: NavTab) {
        _navState.value = _navState.value.selectTab(
            tab = tab,
            streamState = _streamState.value,
            hasDestinations = destinationRepository.count() > 0,
        )
        syncPreviewLifecycle()
    }

    fun navigateToConfiguration(screen: Screen) {
        _navState.value = _navState.value.navigateToConfiguration(screen, _streamState.value)
        syncPreviewLifecycle()
    }

    fun openEditDestination(id: String) {
        _navState.value = _navState.value.openEditDestination(id, _streamState.value)
        syncPreviewLifecycle()
    }

    fun navigateBack() {
        _navState.value = _navState.value.navigateBack(
            hasDestinations = destinationRepository.count() > 0,
        )
        syncPreviewLifecycle()
    }

    private fun syncNavigationWithDestinations() {
        _navState.value = _navState.value.syncWithDestinations(
            hasDestinations = destinationRepository.count() > 0,
            settingsLoaded = _settingsLoaded.value,
        )
        syncPreviewLifecycle()
    }

    private fun syncPreviewLifecycle() {
        val previewBackend = mediaBackend as? DesktopPreviewMediaBackend ?: return
        if (!_settingsLoaded.value) return
        if (_navState.value.currentScreen == Screen.PREVIEW || _streamState.value.locksConfiguration) {
            previewBackend.updatePreviewConfig(_videoSettings.value)
        } else {
            previewBackend.stopPreview()
        }
    }

    // --- Destinations ---

    fun addDestination(
        name: String,
        url: String,
        key: String,
        colorHex: String = Destination.DEFAULT_COLOR_HEX,
    ): String? {
        if (!_settingsLoaded.value) return SETTINGS_LOADING_MESSAGE
        if (_streamState.value.locksConfiguration) return CONFIGURATION_LOCKED_MESSAGE
        val error = RtmpValidator.validateDestination(url, key, name)
        if (error != null) return error

        val destination = Destination(
            id = "dest-${System.currentTimeMillis()}-${idCounter++}",
            name = name.trim(),
            rtmpUrl = url.trim(),
            streamKey = key.trim(),
            colorHex = colorHex,
        )
        destinationRepository.addDestination(destination)
        return null
    }

    fun updateDestination(
        id: String,
        name: String,
        url: String,
        key: String,
        colorHex: String,
    ): String? {
        if (!_settingsLoaded.value) return SETTINGS_LOADING_MESSAGE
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
        return null
    }

    fun removeDestination(id: String) {
        if (!_settingsLoaded.value || _streamState.value.locksConfiguration) return
        destinationRepository.removeDestination(id)
    }

    fun toggleDestination(id: String) {
        if (!_settingsLoaded.value || _streamState.value.locksConfiguration) return
        destinationRepository.toggleEnabled(id)
    }

    // --- Settings ---

    fun updateVideoSettings(settings: VideoSettings) {
        if (!_settingsLoaded.value || _streamState.value.locksConfiguration) return
        _videoSettings.value = settings
        persistSettingsAsync()
        syncPreviewLifecycle()
    }

    fun updateStreamMetadata(metadata: StreamMetadata) {
        if (!_settingsLoaded.value || _streamState.value.locksConfiguration) return
        _streamMetadata.value = metadata
        persistSettingsAsync()
    }

    fun updatePauseImage(path: String) {
        if (!capabilities.value.supportsPauseImagePicker) return
        updateVideoSettings(_videoSettings.value.copy(pauseImageUri = path))
    }

    fun clearPauseImage() {
        updateVideoSettings(_videoSettings.value.copy(pauseImageUri = null))
    }

    fun selectScreenSource() {
        val caps = capabilities.value
        if (!caps.screenCaptureAvailable) {
            _statusMessage.value = caps.unavailableStreamingReason
                ?: "Screen capture is not available on this platform yet."
            return
        }
        requestVideoSource(VideoSource.SCREEN)
    }

    fun selectCameraSource() {
        val cameras = capabilities.value.availableVideoSources.filter(VideoSource::usesCamera)
        if (cameras.isEmpty()) {
            _statusMessage.value = "Camera capture is not available on this platform yet."
            return
        }
        val current = _videoSettings.value.source
        val next = if (current.usesCamera && cameras.size > 1) {
            val index = cameras.indexOf(current)
            cameras[(index + 1) % cameras.size]
        } else {
            cameras.first()
        }
        requestVideoSource(next)
    }

    fun toggleMicrophone() {
        if (!capabilities.value.microphoneAvailable) {
            _statusMessage.value = "Microphone capture is not available on this platform yet."
            return
        }
        updateAudioSelection(_audioSettings.value.copy(enableMicrophone = !_audioSettings.value.enableMicrophone))
    }

    fun toggleSystemAudio() {
        if (!capabilities.value.systemAudioAvailable) {
            _statusMessage.value = "System audio capture is not available on this platform yet."
            return
        }
        updateAudioSelection(_audioSettings.value.copy(enableSystemAudio = !_audioSettings.value.enableSystemAudio))
    }

    private fun updateAudioSelection(updated: AudioSettings) {
        if (_streamState.value == StreamState.PREPARING) return
        if (_streamState.value in LIVE_STATES) {
            scope.launch {
                val perm = mediaBackend.checkCapturePermissions(_videoSettings.value.source, updated)
                if (perm !is MediaPermissionState.Granted) {
                    _statusMessage.value = permissionFailureMessage(perm)
                    return@launch
                }
                if (mediaBackend.updateLiveAudio(updated)) {
                    _audioSettings.value = updated
                    persistSettingsAsync()
                } else {
                    _statusMessage.value = "Could not update live audio source"
                }
            }
            return
        }
        _audioSettings.value = updated
        persistSettingsAsync()
    }

    private fun requestVideoSource(source: VideoSource) {
        if (_streamState.value == StreamState.PREPARING || _isSourceSwitching.value) return
        if (_streamState.value in LIVE_STATES) {
            if (source == _videoSettings.value.source) return
            _isSourceSwitching.value = true
            scope.launch {
                try {
                    val perm = mediaBackend.checkCapturePermissions(source, _audioSettings.value)
                    if (perm !is MediaPermissionState.Granted) {
                        _statusMessage.value = permissionFailureMessage(perm)
                        return@launch
                    }
                    if (mediaBackend.switchVideoSource(source)) {
                        _videoSettings.value = _videoSettings.value.copy(source = source)
                        persistSettingsAsync()
                    } else {
                        _statusMessage.value = "Could not switch video source"
                    }
                } finally {
                    _isSourceSwitching.value = false
                }
            }
            return
        }
        updateVideoSettings(_videoSettings.value.copy(source = source))
    }

    // --- Streaming lifecycle ---

    fun validateForStreaming(): String? {
        if (!_settingsLoaded.value) return "Settings are still loading. Try again in a moment."
        val caps = capabilities.value
        if (!caps.supportsLiveStreaming) {
            return caps.unavailableStreamingReason ?: PlatformCapabilities.DESKTOP_CAPTURE_UNAVAILABLE
        }
        val endpoints = StreamEndpointPlanner.enabledEndpoints(
            destinations = destinationRepository.destinations.value,
            providerEndpoints = emptyMap(),
        )
        if (endpoints.isEmpty()) return "No enabled destinations. Add at least one destination."
        return null
    }

    fun startStream() {
        if (_streamState.value.locksConfiguration) return
        val validationError = validateForStreaming()
        if (validationError != null) {
            _statusMessage.value = validationError
            return
        }
        val endpoints = StreamEndpointPlanner.enabledEndpoints(
            destinations = destinationRepository.destinations.value,
            providerEndpoints = emptyMap(),
        )

        _streamState.value = StreamState.PREPARING
        _statusMessage.value = "Preparing stream…"
        _navState.value = _navState.value.copy(currentScreen = Screen.PREVIEW)

        scope.launch {
            val permission = mediaBackend.checkCapturePermissions(
                _videoSettings.value.source,
                _audioSettings.value,
            )
            if (permission !is MediaPermissionState.Granted) {
                _streamState.value = if (permission is MediaPermissionState.Unsupported) {
                    StreamState.IDLE
                } else {
                    StreamState.ERROR
                }
                _statusMessage.value = permissionFailureMessage(permission)
                return@launch
            }
            val result = mediaBackend.startSession(
                endpoints = endpoints,
                videoSettings = _videoSettings.value,
                audioSettings = _audioSettings.value,
            )
            result.onSuccess {
                if (_streamState.value == StreamState.PREPARING) {
                    _streamState.value = StreamState.STREAMING
                    _statusMessage.value = "Live"
                }
            }.onFailure { error ->
                _streamState.value = StreamState.ERROR
                _statusMessage.value = error.message ?: "Failed to start desktop stream"
            }
        }
    }

    fun stopStream() {
        scope.launch {
            mediaBackend.stopSession()
            _streamState.value = StreamState.STOPPED
            _statusMessage.value = "Stream stopped"
            _isSourceSwitching.value = false
            _streamingStats.value = StreamingStats()
        }
    }

    fun pauseVideo() {
        if (_streamState.value != StreamState.STREAMING) return
        scope.launch {
            if (mediaBackend.setVideoHidden(true)) {
                _streamState.value = StreamState.PAUSED
                _statusMessage.value = "Video hidden — audio remains live"
            } else {
                _statusMessage.value = "Could not hide video"
            }
        }
    }

    fun resumeVideo() {
        if (_streamState.value != StreamState.PAUSED) return
        scope.launch {
            if (mediaBackend.setVideoHidden(false)) {
                _streamState.value = StreamState.STREAMING
                _statusMessage.value = "Live"
            } else {
                _statusMessage.value = "Could not restore video"
            }
        }
    }

    override fun onStateChanged(state: StreamState, message: String) {
        _streamState.value = state
        _statusMessage.value = message
        if (!state.locksConfiguration) {
            _isSourceSwitching.value = false
        }
    }

    override fun onStatsUpdated(stats: StreamingStats) {
        _streamingStats.value = stats
    }

    private fun currentSettingsSnapshot(): AppSettings = AppSettings(
        videoSettings = _videoSettings.value,
        audioSettings = _audioSettings.value,
        streamMetadata = _streamMetadata.value,
    )

    private fun persistSettingsAsync() {
        if (!canPersistSettings) return
        val snapshot = currentSettingsSnapshot()
        scope.launch {
            persistenceMutex.withLock {
                runCatching { settingsStore.save(snapshot) }
                    .onSuccess {
                        if (currentSettingsSnapshot() == snapshot) {
                            _settingsWarning.value = null
                        }
                    }
                    .onFailure {
                        _settingsWarning.value = SETTINGS_SAVE_FAILED_MESSAGE
                        LOGGER.log(Level.WARNING, "Failed to persist desktop settings", it)
                    }
            }
        }
    }

    private fun permissionFailureMessage(state: MediaPermissionState): String = when (state) {
        MediaPermissionState.Granted -> ""
        is MediaPermissionState.Required -> state.reason
        is MediaPermissionState.Denied -> state.reason
        is MediaPermissionState.Unsupported -> state.reason
    }

    private companion object {
        const val CONFIGURATION_LOCKED_MESSAGE = "Stop streaming to change setup."
        const val SETTINGS_LOADING_MESSAGE = "Settings are still loading. Try again in a moment."
        const val SETTINGS_SAVE_FAILED_MESSAGE = "Could not save desktop settings to disk."
        val LIVE_STATES = setOf(StreamState.STREAMING, StreamState.PAUSED)
        val LOGGER: Logger = Logger.getLogger(DesktopAppController::class.java.name)
    }
}
