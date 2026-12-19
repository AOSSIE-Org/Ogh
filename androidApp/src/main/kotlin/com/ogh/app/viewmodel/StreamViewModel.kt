package org.aossie.ogh.viewmodel

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pedro.common.ConnectChecker
import org.aossie.ogh.ScreenCaptureService
import org.aossie.ogh.data.AppSettingsStore
import com.ogh.shared.data.DestinationRepository
import com.ogh.shared.domain.AppSettings
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.Destination
import com.ogh.shared.domain.DestinationConnectionStatus
import com.ogh.shared.domain.DestinationType
import com.ogh.shared.domain.LogLevel
import com.ogh.shared.domain.LayerCrop
import com.ogh.shared.domain.LayerFrame
import com.ogh.shared.domain.LayerGeometry
import com.ogh.shared.domain.OverlayContent
import com.ogh.shared.domain.OverlayPosition
import com.ogh.shared.domain.SceneOverlay
import com.ogh.shared.domain.SceneOverlays
import com.ogh.shared.domain.Scene
import com.ogh.shared.domain.SceneCollection
import com.ogh.shared.domain.SceneNames
import com.ogh.shared.domain.PlannedEndpoint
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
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
) : ViewModel(), ConnectChecker {

    // --- Destination Management ---
    val destinationRepository = DestinationRepository()

    // --- Stream State ---
    private val _streamState = MutableStateFlow(StreamState.IDLE)
    val streamState: StateFlow<StreamState> = _streamState.asStateFlow()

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

    /** The user's scenes. The active scene's source always equals [videoSettings]' source. */
    private val _scenes = MutableStateFlow(SceneCollection.default(_videoSettings.value.source))
    val scenes: StateFlow<SceneCollection> = _scenes.asStateFlow()

    /** Layers of the scene the pipeline shows whose content could not be loaded. */
    private val _unavailableOverlayIds = MutableStateFlow<Set<String>>(emptySet())
    val unavailableOverlayIds: StateFlow<Set<String>> = _unavailableOverlayIds.asStateFlow()

    /**
     * Why some of the active scene's layers are missing, shown on Preview before
     * and during a session; null when every visible layer is drawn. Kept apart
     * from [statusMessage] so neither replaces the other.
     */
    private val _layerWarning = MutableStateFlow<String?>(null)
    val layerWarning: StateFlow<String?> = _layerWarning.asStateFlow()

    /**
     * Runs every call that changes what the pipeline shows (layers, live source
     * and scene switches) one at a time, in the order the state changed, so a
     * slower earlier update can never overwrite a later one.
     */
    private val pipelineDispatcher = Dispatchers.IO.limitedParallelism(1)

    /**
     * Increases with every layer update sent to the service, taken when the update
     * is created. The service ignores an update older than one it already applied,
     * so neither a slow queued update nor one sent from another thread can
     * overtake the layers set when a session starts or a source switch begins.
     */
    private val overlayRevision = AtomicLong()

    private val _settingsLoaded = MutableStateFlow(false)
    val settingsLoaded: StateFlow<Boolean> = _settingsLoaded.asStateFlow()

    private var streamStartTimeMs: Long = 0
    private var providerEndpoints: Map<DestinationType, String> = emptyMap()
    private var settingsSnapshot = AppSettings()
    private val settingsSaveRequests = Channel<AppSettings>(Channel.CONFLATED)
    private var stopRequested = false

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

    /** Adds a new destination after validation. Returns error message or null on success. */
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
        log(Subsystems.STREAMER, LogLevel.INFO, "Destination added: ${dest.name}")
        return null
    }

    /** Updates an existing destination. Returns error message or null on success. */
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
            )
        )
        log(Subsystems.STREAMER, LogLevel.INFO, "Destination updated: ${name.trim()}")
        return null
    }

    /** Removes a destination by ID. */
    fun removeDestination(id: String) {
        if (_streamState.value.locksConfiguration) return
        val dest = destinationRepository.getById(id)
        destinationRepository.removeDestination(id)
        log(Subsystems.STREAMER, LogLevel.INFO, "Destination removed: ${dest?.name ?: id}")
    }

    /** Toggles enabled/disabled state of a destination. */
    fun toggleDestination(id: String) {
        if (_streamState.value.locksConfiguration) return
        destinationRepository.toggleEnabled(id)
    }

    /** Adds the one destination owned by a newly connected provider account. */
    fun addProviderDestination(provider: StreamingProvider) {
        if (_streamState.value.locksConfiguration) return
        destinationRepository.addProviderDestination(provider)
    }

    /** Removes a provider destination after its account is disconnected. */
    fun removeProviderDestination(provider: StreamingProvider) {
        if (_streamState.value.locksConfiguration) return
        destinationRepository.removeProviderDestination(provider)
    }

    // --- Settings Updates ---

    fun updateVideoSettings(settings: VideoSettings) {
        if (_streamState.value.locksConfiguration) return
        _videoSettings.value = settings
        // Source controls edit the active scene, so the two never disagree.
        _scenes.value = _scenes.value.withActiveSource(settings.source)
        persistSettings()
    }

    // --- Scenes ---

    /** Adds a scene after validating its name. Returns an error message or null on success. */
    fun addScene(name: String, source: VideoSource): String? {
        if (_streamState.value.locksConfiguration) return CONFIGURATION_LOCKED_MESSAGE
        val current = _scenes.value
        SceneNames.validate(name, current.scenes)?.let { return it }
        updateScenes(current.added(Scene(generateSceneId(), name.trim(), source)))
        log(Subsystems.STREAMER, LogLevel.INFO, "Scene added")
        return null
    }

    /** Renames a scene. Returns an error message or null on success. */
    fun renameScene(id: String, name: String): String? {
        if (_streamState.value.locksConfiguration) return CONFIGURATION_LOCKED_MESSAGE
        val current = _scenes.value
        if (current.find(id) == null) return SCENE_NOT_FOUND_MESSAGE
        SceneNames.validate(name, current.scenes, editingId = id)?.let { return it }
        updateScenes(current.renamed(id, name.trim()))
        return null
    }

    /** Inserts a copy of a scene directly after it. Returns an error message or null on success. */
    fun duplicateScene(id: String): String? {
        if (_streamState.value.locksConfiguration) return CONFIGURATION_LOCKED_MESSAGE
        val current = _scenes.value
        if (current.find(id) == null) return SCENE_NOT_FOUND_MESSAGE
        updateScenes(current.duplicated(id, generateSceneId()))
        return null
    }

    /** Moves a scene one position up (negative) or down (positive) in the list. */
    fun moveScene(id: String, offset: Int) {
        if (_streamState.value.locksConfiguration) return
        updateScenes(_scenes.value.moved(id, offset))
    }

    /** Deletes a scene. The last remaining scene cannot be deleted. */
    fun deleteScene(id: String): String? {
        if (_streamState.value.locksConfiguration) return CONFIGURATION_LOCKED_MESSAGE
        val current = _scenes.value
        if (current.find(id) == null) return SCENE_NOT_FOUND_MESSAGE
        if (current.scenes.size == 1) return "Keep at least one scene"
        updateScenes(current.removed(id))
        return null
    }

    /**
     * Activates a scene whose source is already being captured, or any scene
     * before a session. While live, a scene with a different source must be
     * reached through [switchLiveVideoSource] so the pipeline changes first;
     * this returns false for it and nothing changes.
     */
    fun selectScene(id: String): Boolean {
        val state = _streamState.value
        if (state == StreamState.PREPARING || _isSourceSwitching.value) return false
        val scene = _scenes.value.find(id) ?: return false
        val isLive = state == StreamState.STREAMING || state == StreamState.PAUSED
        if (isLive && scene.source != _videoSettings.value.source) return false
        val service = ScreenCaptureService.instance
        if (!isLive || service == null) {
            updateScenes(_scenes.value.selected(id))
            return true
        }
        // Live: the scene becomes active once the pipeline draws its layers, and
        // other selections wait until then, like a source switch.
        _isSourceSwitching.value = true
        viewModelScope.launch {
            try {
                val revision = overlayRevision.incrementAndGet()
                withContext(pipelineDispatcher) { service.setSceneOverlays(scene.overlays, revision) }
                if (_streamState.value in setOf(StreamState.STREAMING, StreamState.PAUSED)) {
                    _scenes.value = _scenes.value.selected(id)
                    refreshLayerWarning()
                    persistSettings()
                }
            } finally {
                _isSourceSwitching.value = false
            }
        }
        return true
    }

    /**
     * Sends the active scene's layers to the service again, for example after it
     * was (re)bound; this also retries images that could not be read before.
     */
    fun onPipelineConnected() = pushActiveOverlays()

    // --- Scene overlays ---

    /** Adds an image overlay on top of a scene. Returns an error message or null on success. */
    fun addImageOverlay(sceneId: String, uri: String, position: OverlayPosition = OverlayPosition.TOP_RIGHT): String? =
        addOverlay(sceneId, OverlayContent.Image(uri), position)

    /** Adds a text overlay on top of a scene. Returns an error message or null on success. */
    fun addTextOverlay(
        sceneId: String,
        text: String,
        colorHex: String,
        position: OverlayPosition = OverlayPosition.BOTTOM_BAR,
    ): String? {
        SceneOverlays.validateText(text)?.let { return it }
        return addOverlay(sceneId, OverlayContent.Text(text.trim(), colorHex), position)
    }

    /** Changes a text overlay's text and color. Returns an error message or null on success. */
    fun updateTextOverlay(sceneId: String, overlayId: String, text: String, colorHex: String): String? {
        SceneOverlays.validateText(text)?.let { return it }
        return updateOverlay(sceneId, overlayId) { overlay ->
            if (overlay.content is OverlayContent.Text) {
                overlay.copy(content = OverlayContent.Text(text.trim(), colorHex))
            } else {
                overlay
            }
        }
    }

    fun setOverlayPosition(sceneId: String, overlayId: String, position: OverlayPosition) {
        updateUnlockedOverlay(sceneId, overlayId) { it.copy(frame = position.frame) }
    }

    /**
     * Places a layer freely, as the scene editor does: its frame (kept inside
     * the canvas and above the minimum size) and its rotation. Returns an error
     * message, or null on success.
     */
    fun updateOverlayLayout(sceneId: String, overlayId: String, frame: LayerFrame, rotationDegrees: Float): String? {
        if (!rotationDegrees.isFinite() || listOf(frame.x, frame.y, frame.width, frame.height).any { !it.isFinite() }) {
            return "This position can't be used"
        }
        return updateUnlockedOverlay(sceneId, overlayId) {
            it.copy(frame = LayerGeometry.clamp(frame), rotationDegrees = LayerGeometry.normalizeRotation(rotationDegrees))
        }
    }

    /** Crops an image layer. Returns an error message, or null on success. */
    fun setOverlayCrop(sceneId: String, overlayId: String, crop: LayerCrop): String? {
        if (!crop.isValid) return "Keep at least 10 % of the image in each direction"
        val overlay = _scenes.value.find(sceneId)?.overlays?.firstOrNull { it.id == overlayId }
        if (overlay != null && overlay.content !is OverlayContent.Image) return "Only image layers can be cropped"
        return updateUnlockedOverlay(sceneId, overlayId) { it.copy(crop = crop) }
    }

    /** Locks or unlocks a layer's frame, rotation and crop, and its removal. */
    fun setOverlayLocked(sceneId: String, overlayId: String, locked: Boolean) {
        updateOverlay(sceneId, overlayId) { it.copy(locked = locked) }
    }

    fun toggleOverlayVisibility(sceneId: String, overlayId: String) {
        updateOverlay(sceneId, overlayId) { it.copy(visible = !it.visible) }
    }

    /** Moves an overlay toward the top (positive) or bottom (negative) of the scene. */
    fun moveOverlay(sceneId: String, overlayId: String, offset: Int) {
        if (_streamState.value.locksConfiguration) return
        updateScenes(_scenes.value.overlayMoved(sceneId, overlayId, offset))
    }

    /** Removes an overlay and returns it, or null when nothing was removed. */
    fun removeOverlay(sceneId: String, overlayId: String): SceneOverlay? {
        if (_streamState.value.locksConfiguration) return null
        val overlay = _scenes.value.find(sceneId)?.overlays?.firstOrNull { it.id == overlayId } ?: return null
        if (overlay.locked) return null
        updateScenes(_scenes.value.overlayRemoved(sceneId, overlayId))
        return overlay
    }

    /** Whether any scene still shows the image at [uri], so its read access must be kept. */
    fun isImageUsedByScenes(uri: String): Boolean = _scenes.value.scenes.any { scene ->
        scene.overlays.any { (it.content as? OverlayContent.Image)?.uri == uri }
    }

    /** Records which of the active scene's overlays the pipeline could not draw. */
    fun updateUnavailableOverlays(ids: Set<String>) {
        _unavailableOverlayIds.value = ids
        refreshLayerWarning()
    }

    private fun addOverlay(sceneId: String, content: OverlayContent, position: OverlayPosition): String? {
        if (_streamState.value.locksConfiguration) return CONFIGURATION_LOCKED_MESSAGE
        val scene = _scenes.value.find(sceneId) ?: return SCENE_NOT_FOUND_MESSAGE
        if (scene.overlays.size >= SceneOverlays.MAX_PER_SCENE) {
            return "A scene can have up to ${SceneOverlays.MAX_PER_SCENE} layers"
        }
        val overlay = SceneOverlay(id = generateOverlayId(), content = content, frame = position.frame)
        updateScenes(_scenes.value.overlayAdded(sceneId, overlay))
        log(Subsystems.STREAMER, LogLevel.INFO, "Scene layer added")
        return null
    }

    /** Like [updateOverlay], but a locked layer is left unchanged. */
    private fun updateUnlockedOverlay(
        sceneId: String,
        overlayId: String,
        transform: (SceneOverlay) -> SceneOverlay,
    ): String? {
        val overlay = _scenes.value.find(sceneId)?.overlays?.firstOrNull { it.id == overlayId }
        if (overlay?.locked == true && !_streamState.value.locksConfiguration) return LAYER_LOCKED_MESSAGE
        return updateOverlay(sceneId, overlayId, transform)
    }

    private fun updateOverlay(
        sceneId: String,
        overlayId: String,
        transform: (SceneOverlay) -> SceneOverlay,
    ): String? {
        if (_streamState.value.locksConfiguration) return CONFIGURATION_LOCKED_MESSAGE
        val overlay = _scenes.value.find(sceneId)?.overlays?.firstOrNull { it.id == overlayId }
            ?: return "Layer not found"
        updateScenes(_scenes.value.overlayUpdated(sceneId, transform(overlay)))
        return null
    }

    /** Applies [scenes] and keeps the captured source equal to the active scene's source. */
    private fun updateScenes(scenes: SceneCollection) {
        val previousOverlays = _scenes.value.active.overlays
        _scenes.value = scenes
        if (_videoSettings.value.source != scenes.active.source) {
            _videoSettings.value = _videoSettings.value.copy(source = scenes.active.source)
        }
        if (scenes.active.overlays != previousOverlays) pushActiveOverlays()
        refreshLayerWarning()
        persistSettings()
    }

    /** Queues the active scene's layers for the service, behind any earlier pipeline update. */
    private fun pushActiveOverlays() {
        val service = ScreenCaptureService.instance ?: return
        val overlays = _scenes.value.active.overlays
        val revision = overlayRevision.incrementAndGet()
        viewModelScope.launch(pipelineDispatcher) { service.setSceneOverlays(overlays, revision) }
    }

    private fun refreshLayerWarning() {
        val scene = _scenes.value.active
        val missing = scene.overlays.count { it.visible && it.id in _unavailableOverlayIds.value }
        _layerWarning.value = when (missing) {
            0 -> null
            1 -> "1 layer in ${scene.name} can't be shown"
            else -> "$missing layers in ${scene.name} can't be shown"
        }
    }

    fun updateAudioSettings(settings: AudioSettings) {
        if (_streamState.value.locksConfiguration) return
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
        if (_streamState.value !in setOf(
                StreamState.STREAMING,
                StreamState.PAUSED,
            )
        ) {
            return
        }

        _audioSettings.value = settings
        persistSettings()
    }

    fun reportLiveAudioFailure(message: String) {
        if (_streamState.value in setOf(
                StreamState.STREAMING,
                StreamState.PAUSED,
            )
        ) {
            _statusMessage.value = message
        }
    }

    /** Updates global metadata used for every supported provider broadcast. */
    fun updateStreamMetadata(metadata: StreamMetadata) {
        if (_streamState.value.locksConfiguration) return
        _streamMetadata.value = metadata
        persistSettings()
    }

    private fun applySettingsSnapshot(settings: AppSettings) {
        settingsSnapshot = settings
        _videoSettings.value = settings.videoSettings
        _audioSettings.value = settings.audioSettings
        _streamMetadata.value = settings.streamMetadata
        _scenes.value = settings.scenes
        refreshLayerWarning()
        pushActiveOverlays()
    }

    private fun persistSettings() {
        val snapshot = settingsSnapshot.copy(
            videoSettings = _videoSettings.value,
            audioSettings = _audioSettings.value,
            streamMetadata = _streamMetadata.value,
            scenes = _scenes.value,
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
        if (_streamState.value.locksConfiguration) return false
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
        service.configureDestinations(endpoints.size)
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

        log(
            Subsystems.RTMP,
            LogLevel.INFO,
            "Starting stream to ${endpoints.size} enabled destination(s)",
        )
        streamStartTimeMs = System.currentTimeMillis()

        // The first published frame must already show this scene's layers.
        service.setSceneOverlays(_scenes.value.active.overlays, overlayRevision.incrementAndGet())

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

    /** Keeps RTMP and audio live while replacing only the video. */
    fun pauseVideo() {
        if (_streamState.value != StreamState.STREAMING) return
        if (ScreenCaptureService.instance?.pauseVideo() == true) {
            _streamState.value = StreamState.PAUSED
            _statusMessage.value = "Video hidden — audio remains live"
            log(Subsystems.CAPTURE, LogLevel.INFO, "Video replaced with pause image")
        } else {
            _statusMessage.value = "Could not hide video"
        }
    }

    /** Restores the configured screen or camera source without reconnecting RTMP. */
    fun resumeVideo() {
        if (_streamState.value != StreamState.PAUSED) return
        if (ScreenCaptureService.instance?.resumeVideo() == true) {
            _streamState.value = StreamState.STREAMING
            _statusMessage.value = "Live"
            log(Subsystems.CAPTURE, LogLevel.INFO, "Live video restored")
        } else {
            _statusMessage.value = "Could not restore video"
        }
    }

    /**
     * Switches the active full-frame source without reconnecting RTMP outputs.
     *
     * With [sceneId], the switch activates that scene once the pipeline has
     * changed; without it, the source becomes the active scene's new source.
     * A failed switch changes neither.
     */
    fun switchLiveVideoSource(
        source: VideoSource,
        resultCode: Int? = null,
        data: Intent? = null,
        sceneId: String? = null,
    ) {
        if (_streamState.value !in setOf(StreamState.STREAMING, StreamState.PAUSED)) return
        if (_isSourceSwitching.value || source == _videoSettings.value.source) return
        val targetScene = sceneId?.let { id ->
            _scenes.value.find(id)?.takeIf { it.source == source } ?: return
        }
        val service = ScreenCaptureService.instance ?: run {
            _statusMessage.value = "Streaming service is unavailable"
            return
        }

        _isSourceSwitching.value = true
        _statusMessage.value = "Switching to ${targetScene?.name ?: source.displayName}…"
        viewModelScope.launch {
            try {
                val overlays = targetScene?.overlays ?: _scenes.value.active.overlays
                val revision = overlayRevision.incrementAndGet()
                val switched = withContext(pipelineDispatcher) {
                    service.switchVideoSource(source, resultCode, data, overlays, revision)
                }
                if (_streamState.value in setOf(StreamState.STREAMING, StreamState.PAUSED)) {
                    if (switched) {
                        _videoSettings.value = _videoSettings.value.copy(source = source)
                        _scenes.value = targetScene
                            ?.let { _scenes.value.selected(it.id) }
                            ?: _scenes.value.withActiveSource(source)
                        refreshLayerWarning()
                        persistSettings()
                        _statusMessage.value = if (_streamState.value == StreamState.PAUSED) {
                            "Video hidden — ${targetScene?.name ?: source.displayName} selected"
                        } else {
                            "Live"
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
        ScreenCaptureService.instance?.finishSession()
        _streamState.value = StreamState.STOPPED
        _statusMessage.value = "Stream stopped"
        _isSourceSwitching.value = false
        _streamingStats.value = StreamingStats()
        _destinationStatuses.value = emptyMap()
        providerEndpoints = emptyMap()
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
        _streamState.value = StreamState.PREPARING
        _statusMessage.value = "Connecting…"
        log(Subsystems.RTMP, LogLevel.INFO, "Connection started")
    }

    override fun onConnectionSuccess() {
        if (_streamState.value != StreamState.PAUSED) {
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
        _statusMessage.value = "Connection failed: $reason"
        log(Subsystems.RTMP, LogLevel.ERROR, "Connection failed: $reason")
    }

    override fun onDisconnect() {
        if (stopRequested) {
            _streamState.value = StreamState.STOPPED
            _statusMessage.value = "Stream stopped"
            return
        }
        _streamState.value = StreamState.STOPPED
        _statusMessage.value = "Disconnected"
        _streamingStats.value = StreamingStats()
        log(Subsystems.RTMP, LogLevel.WARNING, "Disconnected from server")
    }

    override fun onAuthError() {
        if (stopRequested) return
        _streamState.value = StreamState.ERROR
        _statusMessage.value = "Authentication failed"
        log(Subsystems.RTMP, LogLevel.ERROR, "Authentication error")
    }

    override fun onAuthSuccess() {
        _statusMessage.value = "Authenticated"
        log(Subsystems.RTMP, LogLevel.INFO, "Authentication successful")
    }

    // --- Utilities ---

    private var idCounter = 0L

    private fun generateId(): String = "dest-${System.currentTimeMillis()}-${idCounter++}"

    private fun generateSceneId(): String = "scene-${System.currentTimeMillis()}-${idCounter++}"

    private fun generateOverlayId(): String = "overlay-${System.currentTimeMillis()}-${idCounter++}"

    private companion object {
        const val CONFIGURATION_LOCKED_MESSAGE = "Stop streaming to change setup."
        const val SCENE_NOT_FOUND_MESSAGE = "Scene not found"
        const val LAYER_LOCKED_MESSAGE = "Unlock this layer to change it"
        val LOGGER: Logger = Logger.getLogger(StreamViewModel::class.java.name)
    }
}
