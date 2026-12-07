package org.aossie.ogh.desktop.app

import com.ogh.shared.data.AppSettingsStore
import com.ogh.shared.data.DestinationRepository
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.Destination
import com.ogh.shared.domain.DestinationType
import com.ogh.shared.domain.LogLevel
import com.ogh.shared.domain.PlatformCapabilities
import com.ogh.shared.domain.ProviderAccount
import com.ogh.shared.domain.StreamMetadata
import com.ogh.shared.domain.StreamSessionCoordinator
import com.ogh.shared.domain.StreamState
import com.ogh.shared.domain.StreamingProvider
import com.ogh.shared.domain.StreamingStats
import com.ogh.shared.domain.Subsystems
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import com.ogh.shared.ui.navigation.NavTab
import com.ogh.shared.ui.navigation.Screen
import java.awt.GraphicsEnvironment
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.aossie.ogh.desktop.media.DesktopMediaBackend
import org.aossie.ogh.desktop.media.MediaBackendCallbacks
import org.aossie.ogh.desktop.oauth.DesktopProviderAuth
import org.aossie.ogh.desktop.permissions.BackendDesktopPermissionManager
import org.aossie.ogh.desktop.permissions.DesktopPermissionManager
import org.aossie.ogh.desktop.permissions.MediaPermission
import org.aossie.ogh.desktop.security.DesktopDestinationStorage
import org.aossie.ogh.desktop.security.DesktopTokenStore

class DesktopAppController(
    private val settingsStore: AppSettingsStore,
    private val destinationStorage: DesktopDestinationStorage,
    private val tokenStore: DesktopTokenStore,
    val mediaBackend: DesktopMediaBackend,
    private val providerAuth: DesktopProviderAuth,
    val permissionManager: DesktopPermissionManager = BackendDesktopPermissionManager(mediaBackend),
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val supportsFileChooser: Boolean = !GraphicsEnvironment.isHeadless(),
    clockMs: () -> Long = System::currentTimeMillis,
) : MediaBackendCallbacks {

    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private val coordinator = StreamSessionCoordinator(
        scope = scope,
        settingsStore = settingsStore,
        clockMs = clockMs,
        onLog = ::log,
    )

    val destinationRepository: DestinationRepository
        get() = coordinator.destinationRepository

    val streamState: StateFlow<StreamState> = coordinator.streamState
    val statusMessage: StateFlow<String> = coordinator.statusMessage
    val streamingStats: StateFlow<StreamingStats> = coordinator.streamingStats
    val isSourceSwitching: StateFlow<Boolean> = coordinator.isSourceSwitching
    val videoSettings: StateFlow<VideoSettings> = coordinator.videoSettings
    val audioSettings: StateFlow<AudioSettings> = coordinator.audioSettings
    val streamMetadata: StateFlow<StreamMetadata> = coordinator.streamMetadata
    val settingsLoaded: StateFlow<Boolean> = coordinator.settingsLoaded
    val connectedAccounts: StateFlow<Map<StreamingProvider, ProviderAccount>> = tokenStore.accounts

    private val _currentScreen = MutableStateFlow(Screen.SETTINGS)
    val currentScreen: StateFlow<Screen> = _currentScreen.asStateFlow()

    private var previousRootScreen: Screen = Screen.SETTINGS

    private val _editDestinationId = MutableStateFlow<String?>(null)
    val editDestinationId: StateFlow<String?> = _editDestinationId.asStateFlow()

    private val _bannerMessage = MutableStateFlow<String?>(null)
    val bannerMessage: StateFlow<String?> = _bannerMessage.asStateFlow()

    private val _capabilitiesFlow = MutableStateFlow(buildCapabilities())
    val capabilitiesFlow: StateFlow<PlatformCapabilities> = _capabilitiesFlow.asStateFlow()

    val capabilities: PlatformCapabilities
        get() = _capabilitiesFlow.value

    private var started = false
    private var shutDown = false
    private val destinationRevision = AtomicLong(0L)
    private val savedDestinationRevision = AtomicLong(0L)
    private var sourceSelectionInFlight = false
    private var audioUpdateInFlight = false
    private val destinationSaveRequests = Channel<Pair<Long, List<Destination>>>(Channel.CONFLATED)

    fun refreshCapabilities() {
        _capabilitiesFlow.value = buildCapabilities()
    }

    fun start() {
        if (started || shutDown) return
        started = true
        destinationRepository.restoreManualDestinations(destinationStorage.load())
        destinationRepository.onChanged = { updated ->
            val rev = destinationRevision.incrementAndGet()
            destinationSaveRequests.trySend(rev to updated)
        }
        scope.launch(ioDispatcher) {
            for ((rev, updated) in destinationSaveRequests) {
                if (destinationStorage.save(updated)) {
                    savedDestinationRevision.updateAndGet { prev -> maxOf(prev, rev) }
                }
            }
        }
        tokenStore.accounts.value.keys.forEach(coordinator::addProviderDestination)

        val readError = destinationStorage.lastReadError ?: tokenStore.lastReadError
        if (readError != null) {
            showBanner("$readError. Stored entries were preserved.")
        }

        val initialScreen = if (destinationRepository.destinations.value.isEmpty()) {
            Screen.SETTINGS
        } else {
            Screen.PREVIEW
        }
        _currentScreen.value = initialScreen
        previousRootScreen = initialScreen
    }

    fun selectTab(tab: NavTab) {
        if (streamState.value.locksConfiguration) return
        if (tab == NavTab.STREAM && destinationRepository.destinations.value.isEmpty()) return
        val target = tab.screen
        if (target != _currentScreen.value) {
            if (target == Screen.ABOUT) {
                previousRootScreen = _currentScreen.value
            }
            _currentScreen.value = target
        }
    }

    fun navigateTo(screen: Screen, destinationId: String? = null) {
        if (streamState.value.locksConfiguration && screen != Screen.PREVIEW) return
        if (screen == Screen.PREVIEW && destinationRepository.destinations.value.isEmpty()) return
        if (screen == Screen.EDIT_DESTINATION) {
            _editDestinationId.value = destinationId
        }
        _currentScreen.value = screen
    }

    fun navigateBack() {
        if (streamState.value.locksConfiguration) {
            _currentScreen.value = Screen.PREVIEW
            return
        }
        _currentScreen.value = when (_currentScreen.value) {
            Screen.ADD_DESTINATION, Screen.EDIT_DESTINATION -> Screen.DESTINATIONS
            Screen.DESTINATIONS, Screen.ACCOUNTS -> Screen.SETTINGS
            Screen.ABOUT -> if (destinationRepository.count() > 0 && previousRootScreen != Screen.ABOUT) {
                previousRootScreen
            } else {
                Screen.SETTINGS
            }
            Screen.SETTINGS -> if (destinationRepository.count() > 0) {
                Screen.PREVIEW
            } else {
                Screen.SETTINGS
            }
            Screen.PREVIEW -> Screen.PREVIEW
        }
    }

    fun canNavigateBack(): Boolean =
        !streamState.value.locksConfiguration &&
            _currentScreen.value != Screen.PREVIEW &&
            !(_currentScreen.value == Screen.SETTINGS && destinationRepository.destinations.value.isEmpty())

    fun addDestination(name: String, url: String, key: String, colorHex: String): String? {
        val error = coordinator.addDestination(name, url, key, colorHex)
        if (error == null && !destinationStorage.isAvailable) {
            showBanner("OS credential storage unavailable — destination kept for this session only")
        }
        return error
    }

    fun updateDestination(id: String, name: String, url: String, key: String, colorHex: String): String? =
        coordinator.updateDestination(id, name, url, key, colorHex)

    fun removeDestination(id: String) {
        coordinator.removeDestination(id)
        if (destinationRepository.destinations.value.isEmpty() && !streamState.value.locksConfiguration) {
            _currentScreen.value = Screen.SETTINGS
        }
    }

    fun toggleDestination(id: String) = coordinator.toggleDestination(id)

    fun updateVideoSettings(settings: VideoSettings) = coordinator.updateVideoSettings(settings)

    fun updateStreamMetadata(metadata: StreamMetadata) = coordinator.updateStreamMetadata(metadata)

    fun setPauseImagePath(path: String?) {
        if (!capabilities.supportsPauseImageSelection && path != null) {
            showBanner("Pause image selection is unavailable in this environment")
            return
        }
        coordinator.updateVideoSettings(videoSettings.value.copy(pauseImageUri = path))
    }

    fun selectVideoSource(source: VideoSource) {
        if (streamState.value == StreamState.PREPARING || isSourceSwitching.value || sourceSelectionInFlight) return
        if (!capabilities.supportsVideoSource(source)) {
            showBanner(
                capabilities.unavailableCaptureReason
                    ?: "${source.displayName} is unavailable on ${mediaBackend.backendName}",
            )
            return
        }

        val permission = permissionForSource(source)
        sourceSelectionInFlight = true
        scope.launch {
            try {
                val permResult = ensurePermission(permission)
                if (!permResult.isGranted) {
                    showBanner(permResult.message ?: "${permission.displayName} permission is required")
                    return@launch
                }
                if (streamState.value in setOf(StreamState.STREAMING, StreamState.PAUSED)) {
                    if (!capabilities.supportsLiveVideoSourceSwitch) {
                        showBanner("Live source switching is not supported by this backend")
                        return@launch
                    }
                    if (source == videoSettings.value.source) return@launch
                    coordinator.setSourceSwitching(true, "Switching to ${source.displayName}…")
                    try {
                        val switched = kotlinx.coroutines.withContext(ioDispatcher) {
                            mediaBackend.switchVideoSource(source)
                        }
                        if (switched) {
                            coordinator.applyLiveVideoSourceSuccess(source)
                        } else {
                            coordinator.setStatusMessage("Could not switch video source")
                        }
                    } finally {
                        coordinator.setSourceSwitching(false)
                    }
                } else {
                    coordinator.updateVideoSettings(videoSettings.value.copy(source = source))
                    kotlinx.coroutines.withContext(ioDispatcher) {
                        if (source.usesCamera) {
                            mediaBackend.startPreview(source)
                        } else {
                            mediaBackend.stopPreview()
                        }
                    }
                }
            } finally {
                sourceSelectionInFlight = false
            }
        }
    }

    fun selectCameraOrFlip() {
        val cameras = capabilities.supportedVideoSources.filter(VideoSource::usesCamera)
        if (cameras.isEmpty()) {
            showBanner(capabilities.unavailableCaptureReason ?: "No compatible camera is available")
            return
        }
        val currentIndex = cameras.indexOf(videoSettings.value.source)
        val next = if (currentIndex < 0) cameras.first() else cameras[(currentIndex + 1) % cameras.size]
        selectVideoSource(next)
    }

    fun toggleMicrophone() {
        if (!capabilities.supportsMicrophone) {
            showBanner(capabilities.unavailableCaptureReason ?: "Microphone capture is unavailable")
            return
        }
        val target = audioSettings.value.copy(enableMicrophone = !audioSettings.value.enableMicrophone)
        updateAudioSelection(target, MediaPermission.MICROPHONE)
    }

    fun toggleSystemAudio() {
        if (!capabilities.supportsSystemAudio) {
            showBanner(capabilities.unavailableCaptureReason ?: "System audio capture is unavailable")
            return
        }
        val target = audioSettings.value.copy(enableSystemAudio = !audioSettings.value.enableSystemAudio)
        updateAudioSelection(target, MediaPermission.SYSTEM_AUDIO)
    }

    private fun updateAudioSelection(target: AudioSettings, permission: MediaPermission) {
        val isLive = streamState.value in setOf(StreamState.STREAMING, StreamState.PAUSED)
        if (!isLive) {
            coordinator.updateAudioSettings(target)
            return
        }
        if (!capabilities.supportsLiveAudioToggle) {
            showBanner("Live audio switching is not supported by this backend")
            return
        }
        if (audioUpdateInFlight) return
        audioUpdateInFlight = true
        scope.launch {
            try {
                val enabling = (permission == MediaPermission.MICROPHONE && target.enableMicrophone) ||
                    (permission == MediaPermission.SYSTEM_AUDIO && target.enableSystemAudio)
                if (enabling) {
                    val permResult = ensurePermission(permission)
                    if (!permResult.isGranted) {
                        val msg = permResult.message ?: "${permission.displayName} permission denied"
                        coordinator.reportLiveAudioFailure(msg)
                        showBanner(msg)
                        return@launch
                    }
                }
                val applied = kotlinx.coroutines.withContext(ioDispatcher) {
                    mediaBackend.updateLiveAudio(target.enableMicrophone, target.enableSystemAudio)
                }
                if (applied) {
                    coordinator.commitLiveAudioSettings(target)
                } else {
                    coordinator.reportLiveAudioFailure("Could not change audio source")
                    showBanner("Could not change audio source")
                }
            } finally {
                audioUpdateInFlight = false
            }
        }
    }

    fun startStream() {
        if (!capabilities.canStartStream) {
            val reason = capabilities.unavailableCaptureReason ?: "Desktop capture backend is unavailable"
            showBanner(reason)
            return
        }
        val validationError = coordinator.validateForStreaming()
        if (validationError != null) {
            showBanner(validationError)
            return
        }
        if (!coordinator.beginPreparing()) return

        scope.launch {
            val selectedVideo = videoSettings.value
            if (!capabilities.supportsVideoSource(selectedVideo.source)) {
                val msg = "${selectedVideo.source.displayName} is unavailable on this platform"
                coordinator.preparationFailed(msg)
                showBanner(msg)
                return@launch
            }

            val requiredPermissions = buildList {
                add(permissionForSource(selectedVideo.source))
                if (audioSettings.value.enableMicrophone && capabilities.supportsMicrophone) {
                    add(MediaPermission.MICROPHONE)
                }
                if (audioSettings.value.enableSystemAudio && capabilities.supportsSystemAudio) {
                    add(MediaPermission.SYSTEM_AUDIO)
                }
            }

            for (permission in requiredPermissions) {
                val result = ensurePermission(permission)
                if (!result.isGranted) {
                    val msg = result.message ?: "${permission.displayName} permission denied"
                    coordinator.preparationFailed(msg, isError = false)
                    showBanner(msg)
                    return@launch
                }
            }

            val resolvedEndpoints = resolveProviderEndpoints()
                .onFailure { err ->
                    val msg = err.message ?: "Could not prepare connected accounts"
                    coordinator.preparationFailed(msg)
                    showBanner(msg)
                    return@launch
                }
                .getOrThrow()

            if (streamState.value != StreamState.PREPARING) return@launch

            coordinator.setProviderEndpoints(resolvedEndpoints)
            val endpoints = coordinator.enabledStreamEndpoints()
            if (endpoints.isEmpty()) {
                coordinator.preparationFailed("No stream endpoints are available")
                return@launch
            }

            coordinator.markStreamStarted()
            val startedOk = kotlinx.coroutines.withContext(ioDispatcher) {
                mediaBackend.startStreaming(
                    endpoints = endpoints,
                    videoSettings = selectedVideo,
                    audioSettings = audioSettings.value,
                    callbacks = this@DesktopAppController,
                )
            }
            if (streamState.value == StreamState.STOPPED) {
                if (startedOk) {
                    kotlinx.coroutines.withContext(ioDispatcher) {
                        runCatching { mediaBackend.stopStreaming() }
                    }
                }
                return@launch
            }
            if (!startedOk) {
                coordinator.resetStreamStartTime()
                coordinator.preparationFailed("Failed to start desktop capture backend")
            }
        }
    }

    fun stopStream() {
        coordinator.markStoppedByUser()
        scope.launch(ioDispatcher) {
            runCatching { mediaBackend.stopStreaming() }
        }
    }

    fun pauseVideo() {
        if (streamState.value != StreamState.STREAMING) return
        if (!mediaBackend.capabilities.supportsPauseSlate) {
            showBanner("Pause slate is unavailable on this capture backend")
            return
        }
        scope.launch {
            val paused = kotlinx.coroutines.withContext(ioDispatcher) { mediaBackend.pauseVideo() }
            if (paused) {
                coordinator.markPaused()
            } else {
                coordinator.setStatusMessage("Could not hide video")
            }
        }
    }

    fun resumeVideo() {
        if (streamState.value != StreamState.PAUSED) return
        scope.launch {
            val resumed = kotlinx.coroutines.withContext(ioDispatcher) { mediaBackend.resumeVideo() }
            if (resumed) {
                coordinator.markResumed()
            } else {
                coordinator.setStatusMessage("Could not restore video")
            }
        }
    }

    fun connectProvider(provider: StreamingProvider) {
        if (streamState.value.locksConfiguration) return
        val capability = capabilities.providerCapability(provider)
        if (!capability.supported) {
            showBanner(capability.reason ?: "${provider.displayName} is unavailable on desktop")
            return
        }
        scope.launch {
            val result = kotlinx.coroutines.withContext(ioDispatcher) {
                providerAuth.connect(provider, onStatus = ::showBanner)
            }
            if (streamState.value.locksConfiguration) return@launch
            result.onSuccess { account ->
                if (!tokenStore.saveAccount(account)) {
                    showBanner("OS credential storage is unavailable")
                    return@onSuccess
                }
                coordinator.addProviderDestination(provider)
                showBanner("Connected to ${provider.displayName}")
            }.onFailure { err ->
                showBanner(err.message ?: "Failed to connect ${provider.displayName}")
            }
        }
    }

    fun disconnectProvider(provider: StreamingProvider) {
        if (streamState.value.locksConfiguration) return
        val account = tokenStore.getAccount(provider) ?: return
        scope.launch {
            val result = kotlinx.coroutines.withContext(ioDispatcher) {
                providerAuth.disconnect(provider, account)
            }
            if (streamState.value.locksConfiguration) return@launch
            result.onSuccess {
                tokenStore.removeAccount(provider)
                coordinator.removeProviderDestination(provider)
                if (destinationRepository.destinations.value.isEmpty() && !streamState.value.locksConfiguration) {
                    _currentScreen.value = Screen.SETTINGS
                }
                showBanner("Disconnected from ${provider.displayName}")
            }.onFailure { err ->
                showBanner(err.message ?: "Could not disconnect ${provider.displayName}")
            }
        }
    }

    fun dismissBanner() {
        _bannerMessage.value = null
    }

    fun showBanner(message: String) {
        _bannerMessage.value = message
    }

    fun shutdown() {
        if (shutDown) return
        shutDown = true
        val wasActive = streamState.value.locksConfiguration
        if (wasActive) {
            coordinator.markStoppedByUser()
        }
        val shouldFlushSettings = settingsLoaded.value
        val snapshot = com.ogh.shared.domain.AppSettings(
            videoSettings = videoSettings.value,
            audioSettings = audioSettings.value,
            streamMetadata = streamMetadata.value,
        )
        val destinationsSnapshot = destinationRepository.destinations.value
        destinationSaveRequests.close()
        scope.cancel()
        runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(SHUTDOWN_TIMEOUT_MS) {
                if (wasActive) {
                    runCatching { mediaBackend.stopStreaming() }
                }
                runCatching { mediaBackend.stopPreview() }
                runCatching { mediaBackend.release() }
                if (shouldFlushSettings) {
                    runCatching { settingsStore.save(snapshot) }
                }
                if (started && destinationRevision.get() > savedDestinationRevision.get() && destinationStorage.isAvailable) {
                    runCatching { destinationStorage.save(destinationsSnapshot) }
                }
            }
        }
    }

    private suspend fun ensurePermission(permission: MediaPermission): org.aossie.ogh.desktop.permissions.PermissionCheckResult {
        val current = permissionManager.checkPermission(permission)
        if (current.isGranted || current.state == org.aossie.ogh.desktop.permissions.PermissionState.UNSUPPORTED) {
            return current
        }
        return permissionManager.requestPermission(permission)
    }

    private suspend fun resolveProviderEndpoints(): Result<Map<DestinationType, String>> =
        kotlinx.coroutines.withContext(ioDispatcher) {
            runCatching {
                val enabledTypes = destinationRepository.getEnabledDestinations()
                    .mapTo(mutableSetOf()) { it.type }
                buildMap {
                    if (DestinationType.TWITCH_OAUTH in enabledTypes) {
                        val account = tokenStore.getAccount(StreamingProvider.TWITCH)
                            ?: error("Reconnect Twitch before going live")
                        val endpoint = providerAuth.resolveIngestEndpoint(
                            StreamingProvider.TWITCH,
                            account,
                            streamMetadata.value,
                        ).getOrThrow()
                        put(DestinationType.TWITCH_OAUTH, endpoint)
                    }
                    if (DestinationType.YOUTUBE_OAUTH in enabledTypes) {
                        val account = tokenStore.getAccount(StreamingProvider.YOUTUBE)
                            ?: error("Reconnect YouTube before going live")
                        val endpoint = providerAuth.resolveIngestEndpoint(
                            StreamingProvider.YOUTUBE,
                            account,
                            streamMetadata.value,
                        ).getOrThrow()
                        put(DestinationType.YOUTUBE_OAUTH, endpoint)
                    }
                }
            }
        }

    private fun permissionForSource(source: VideoSource): MediaPermission = when (source) {
        VideoSource.SCREEN -> MediaPermission.SCREEN_CAPTURE
        VideoSource.BACK_CAMERA, VideoSource.FRONT_CAMERA -> MediaPermission.CAMERA
    }

    private fun buildCapabilities(): PlatformCapabilities {
        val media = mediaBackend.capabilities
        val providerSupport = StreamingProvider.entries.associateWith(providerAuth::capabilityFor)
        return PlatformCapabilities(
            supportedVideoSources = media.supportedVideoSources,
            supportsMicrophone = media.supportsMicrophone,
            supportsSystemAudio = media.supportsSystemAudio,
            supportsOrientationLock = false,
            supportsKeepScreenAwake = media.supportsKeepScreenAwake,
            supportsPauseImageSelection = supportsFileChooser,
            supportsLiveVideoSourceSwitch = media.supportsLiveVideoSourceSwitch,
            supportsLiveAudioToggle = media.supportsLiveAudioToggle,
            secureStorageAvailable = destinationStorage.isAvailable,
            unavailableCaptureReason = media.unavailableReason,
            providerSupport = providerSupport,
        )
    }

    // --- AllmediaBackendCallback are here ---

    override fun onConnectionStarted(url: String) {
        scope.launch { coordinator.onConnectionStarted() }
    }

    override fun onConnectionSuccess() {
        scope.launch { coordinator.onConnectionSuccess() }
    }

    override fun onNewBitrate(bitrateBps: Long) {
        scope.launch { coordinator.onNewBitrate(bitrateBps) }
    }

    override fun onConnectionFailed(reason: String) {
        scope.launch { coordinator.onConnectionFailed(reason) }
    }

    override fun onDisconnect() {
        scope.launch { coordinator.onDisconnect() }
    }

    override fun onAuthError() {
        scope.launch { coordinator.onAuthError() }
    }

    override fun onAuthSuccess() {
        scope.launch { coordinator.onAuthSuccess() }
    }

    override fun onCaptureError(reason: String) {
        scope.launch {
            coordinator.preparationFailed(reason)
            showBanner(reason)
        }
    }

    private fun log(subsystem: String, level: LogLevel, message: String) {
        LOGGER.log(
            when (level) {
                LogLevel.TRACE, LogLevel.DEBUG -> Level.FINE
                LogLevel.INFO -> Level.INFO
                LogLevel.WARNING -> Level.WARNING
                LogLevel.ERROR, LogLevel.FATAL -> Level.SEVERE
            },
            "[$subsystem] $message",
        )
    }

    private companion object {
        const val SHUTDOWN_TIMEOUT_MS = 3_000L
        val LOGGER: Logger = Logger.getLogger(DesktopAppController::class.java.name)
    }
}
