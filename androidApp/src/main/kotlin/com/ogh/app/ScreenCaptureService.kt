package org.aossie.ogh

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.annotation.SuppressLint
import android.content.Intent
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.view.Surface
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.pedro.common.ConnectChecker
import com.pedro.encoder.input.sources.audio.InternalAudioSource
import com.pedro.encoder.input.sources.audio.MicrophoneSource
import com.pedro.encoder.input.sources.audio.MixAudioSource
import com.pedro.encoder.input.sources.audio.SilenceAudioSource
import com.pedro.encoder.input.sources.video.NoVideoSource
import com.pedro.encoder.input.sources.video.Camera2Source
import com.pedro.encoder.input.sources.video.VideoSource as EncoderVideoSource
import com.pedro.encoder.input.video.CameraHelper
import com.pedro.encoder.input.gl.render.filters.`object`.ImageObjectFilterRender
import com.pedro.encoder.utils.gl.AspectRatioMode
import com.pedro.encoder.utils.gl.TranslateTo
import com.pedro.library.multiple.MultiStream
import com.pedro.library.multiple.MultiType
import com.ogh.shared.domain.AudioConfig
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.DestinationConnectionStatus
import com.ogh.shared.domain.RecordingPolicy
import com.ogh.shared.domain.RecordingState
import com.ogh.shared.domain.StorageCheck
import com.ogh.shared.domain.VideoConfig
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import com.pedro.library.base.recording.RecordController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground service that manages screen capture and RTMP streaming.
 *
 * Android requires MediaProjection to run inside a foreground service
 * (mandatory since Android 10, enforced with foregroundServiceType since Android 14).
 *
 * This service owns the complete MultiStream lifecycle. A bound, non-foreground
 * instance can prepare and render the idle camera preview. The same pipeline is
 * promoted to a foreground session, publishes RTMP, and is released here.
 *
 * Audio source selection (based on settings):
 * - mic ON + system OFF → MicrophoneSource
 * - mic OFF + system ON → InternalAudioSource (requires MediaProjection)
 * - mic ON + system ON → MixAudioSource (requires MediaProjection)
 * - mic OFF + system OFF → SilenceAudioSource (silent audio track for live audio toggles)
 */
class ScreenCaptureService : Service() {

    companion object {
        private const val TAG = "ScreenCaptureService"
        private const val CHANNEL_ID = "ogh_streaming_channel"
        private const val NOTIFICATION_ID = 10001
        private const val EXTRA_USES_MEDIA_PROJECTION = "uses_media_projection"
        private const val EXTRA_USES_CAMERA = "uses_camera"
        private const val EXTRA_USES_MICROPHONE = "uses_microphone"
        private const val STORAGE_CHECK_INTERVAL_MS = 5_000L

        /** Singleton reference — allows the Activity/ViewModel to communicate with the service. */
        @Volatile
        var instance: ScreenCaptureService? = null
            private set

        /**
         * Application-lifetime IO scope for recording finalization and publication retries
         * that must finish even if the service is stopped or destroyed.
         */
        private val publicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        @Volatile
        private var sharedPendingPublications: PendingPublicationQueue? = null

        private fun pendingPublications(context: Context): PendingPublicationQueue =
            sharedPendingPublications ?: synchronized(this) {
                sharedPendingPublications ?: PendingPublicationQueue(
                    SharedPrefsPendingPublicationStore(context.applicationContext),
                ).also { sharedPendingPublications = it }
            }

        fun startIntent(
            context: Context,
            usesMediaProjection: Boolean,
            usesCamera: Boolean,
            usesMicrophone: Boolean,
        ): Intent = Intent(context, ScreenCaptureService::class.java).apply {
            putExtra(EXTRA_USES_MEDIA_PROJECTION, usesMediaProjection)
            putExtra(EXTRA_USES_CAMERA, usesCamera)
            putExtra(EXTRA_USES_MICROPHONE, usesMicrophone)
        }
    }

    data class CompletedRecordingOutcome(
        val saved: Boolean,
        val isError: Boolean,
        val message: String?,
        val partialSaved: Boolean = false,
    )

    data class SessionSnapshot(
        val isStreaming: Boolean,
        val recordingState: RecordingState,
        val recordingStartedAtMs: Long,
        val recordingNotice: String?,
        val isVideoPaused: Boolean,
        val lastRecordingOutcome: CompletedRecordingOutcome? = null,
    )

    private lateinit var multiStream: MultiStream
    private val recordController = FdAwareRecordController()
    private val binder = LocalBinder()
    private var destinationCount = 1
    private var notificationManager: NotificationManager? = null
    private var mediaProjection: MediaProjection? = null
    private val projectionCallbackHandler = Handler(Looper.getMainLooper())
    private var mediaProjectionCallback: MediaProjection.Callback? = null
    private var screenSource: ReusableScreenSource? = null
    private val mediaProjectionManager: MediaProjectionManager by lazy {
        applicationContext.getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }
    private lateinit var physicalOrientationTracker: PhysicalOrientationTracker
    private val recordingHandleLock = Any()
    @Volatile
    private var activeRecordingHandle: LocalRecordingHandle? = null
    @Volatile
    private var recordingStartedAtMs: Long = 0L
    @Volatile
    private var recordingNotice: String? = null
    @Volatile
    private var lastRecordingOutcome: CompletedRecordingOutcome? = null
    private lateinit var pendingPublications: PendingPublicationQueue
    private var activeFinalizationCount = 0
    @Volatile
    private var foregroundStartPending = false
    @Volatile
    private var cancelPendingForegroundStart = false
    @Volatile
    private var serviceDestroyed = false
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val storageCheckRunnable = object : Runnable {
        override fun run() {
            checkActiveRecordingStorage()
        }
    }

    /** External callback to forward connection events to the UI layer. */
    @Volatile
    var connectionCallback: ConnectChecker? = null

    @Volatile
    var recordingCallback: LocalRecordingListener? = null

    private val statusRouter = DestinationStatusRouter()

    /**
     * Per-output RTMP state for the current pipeline; stale pipelines' callbacks are
     * ignored. When every output of a pipeline has ended, the session that owns that
     * pipeline is released on the main thread (never inside the RTMP callback).
     */
    private val outputs = OutputSessionTracker(
        session = { connectionCallback },
        onAllOutputsEnded = { pipeline ->
            projectionCallbackHandler.post { finishSessionIfCurrent(pipeline) }
        },
        onOutputStatus = statusRouter::report,
        log = { message, isError -> if (isError) Log.e(TAG, message) else Log.i(TAG, message) },
    )

    /**
     * Receives per-destination connection status, by output index (the order of
     * the endpoints passed to [startStreams]), for the pipeline that is current
     * when it is bound; reports from earlier pipelines are dropped.
     */
    fun bindDestinationStatusListener(listener: (index: Int, status: DestinationConnectionStatus) -> Unit) {
        statusRouter.bind(outputs.currentPipeline(), listener)
    }

    private var videoConfig = VideoConfig()
    private var audioConfig = AudioConfig()
    private var micEnabled = true
    private var systemAudioEnabled = false
    private var selectedVideoSource = VideoSource.SCREEN
    private var pauseImageUri: String? = null
    private var videoPaused = false
    private var sessionPrepared = false
    private var previewSurface: Surface? = null
    private var preparedPreview: PreviewConfiguration? = null

    inner class LocalBinder : Binder()

    private data class PreviewConfiguration(
        val source: VideoSource,
        val width: Int,
        val height: Int,
        val fps: Int,
        val bitrate: Int,
    )

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "Service created")

        notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()
        pendingPublications = pendingPublications(applicationContext)

        initializeStream(destinationCount)
        physicalOrientationTracker = PhysicalOrientationTracker(
            applicationContext,
            displayFallbackOrientation(CameraHelper.getCameraOrientation(applicationContext)),
            ::onPhysicalOrientationChanged,
        )
        physicalOrientationTracker.start()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "Service started")
        foregroundStartPending = false
        startForegroundNotification(
            usesMediaProjection = intent?.getBooleanExtra(EXTRA_USES_MEDIA_PROJECTION, false) == true,
            usesCamera = intent?.getBooleanExtra(EXTRA_USES_CAMERA, false) == true,
            usesMicrophone = intent?.getBooleanExtra(EXTRA_USES_MICROPHONE, false) == true,
        )
        if (cancelPendingForegroundStart) {
            cancelPendingForegroundStart = false
            if (!isSessionActive() && !sessionPrepared && activeFinalizationCount == 0) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        // A MediaProjection grant cannot be recreated after process death.
        return START_NOT_STICKY
    }

    fun expectForegroundStart() {
        foregroundStartPending = true
        cancelPendingForegroundStart = false
    }

    fun hasPendingPublicationForFolder(folderUri: String): Boolean =
        ::pendingPublications.isInitialized && pendingPublications.hasPendingForFolder(folderUri)

    override fun onBind(intent: Intent?): IBinder {
        retryPendingPublicationsAsync()
        return binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (!isSessionActive() && activeFinalizationCount == 0) clearPreview()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.i(TAG, "Service destroyed — releasing resources")
        serviceDestroyed = true
        instance = null
        if (::physicalOrientationTracker.isInitialized) physicalOrientationTracker.stop()
        releasePipeline()
    }

    @Synchronized
    private fun releasePipeline() {
        projectionCallbackHandler.removeCallbacks(storageCheckRunnable)
        val recCb = recordingCallback
        val detachedHandle = stopMuxerAndDetachHandle()
        val hasPendingRetries = ::pendingPublications.isInitialized && pendingPublications.snapshotPending().isNotEmpty()
        if (detachedHandle != null || hasPendingRetries) {
            val appCtx = applicationContext
            val queue = if (::pendingPublications.isInitialized) pendingPublications else null
            publicationScope.launch {
                val finalizeResult = detachedHandle?.let { handle ->
                    runCatching {
                        LocalRecordingStorage.finalizeRecordingHandle(appCtx, handle)
                    }.getOrElse { error ->
                        FinalizeResult.FinalizationFailed(error.message ?: "Local recording failed")
                    }.also { queue?.recordIfFailed(it) }
                }
                val retriedResult = retryPendingPublicationsInWorker(
                    appContext = appCtx,
                    queue = queue,
                    forHandle = (finalizeResult as? FinalizeResult.PublicationFailed)?.handle,
                )
                val terminalResult = retriedResult ?: finalizeResult
                if (detachedHandle != null && terminalResult != null) {
                    projectionCallbackHandler.post {
                        deliverTerminalRecordingCallback(
                            callback = recCb,
                            result = terminalResult,
                            reason = null,
                            isError = false,
                        )
                    }
                }
            }
        }
        serviceScope.cancel()
        stopStream()
        if (::multiStream.isInitialized && multiStream.isOnPreview) {
            runCatching { multiStream.stopPreview() }
        }
        if (::multiStream.isInitialized) multiStream.release()
        closeScreenSource()
        clearMediaProjection()
        previewSurface = null
        preparedPreview = null
        sessionPrepared = false
        connectionCallback = null
        recordingCallback = null
        statusRouter.clear()
        outputs.retire()
    }

    // --- Public API for ViewModel/Activity ---

    /** Rebuilds the publisher for the exact number of enabled RTMP destinations. */
    @Synchronized
    fun configureDestinations(count: Int): Boolean {
        require(count > 0) { "At least one destination is required" }
        // A pipeline whose outputs have all ended belongs to the session that just
        // failed; its release is tied to that pipeline, so a new session gets a new one
        // unless local recording is still keeping the MultiStream pipeline alive.
        if (outputs.canReuseCurrent(count)) return true
        if (hasActiveRecordingWork()) {
            val currentPipeline = outputs.currentPipeline()
            if (currentPipeline == null || currentPipeline.outputCount != count) return false
            stopStream()
            outputs.endCurrentAttempt()
            return outputs.restartEndedGeneration(count)
        }

        clearPreview()
        stopStream()
        multiStream.release()
        destinationCount = count
        initializeStream(count)
        preparedPreview = null
        sessionPrepared = false
        return true
    }

    /**
     * Attaches the selected live source, or prepares an idle camera, on the
     * same pipeline used for publishing. No second capture owner is created.
     */
    @Synchronized
    fun showPreview(
        surface: Surface,
        surfaceWidth: Int,
        surfaceHeight: Int,
        settings: VideoSettings,
        outputCount: Int,
    ): Boolean {
        if (!surface.isValid) return false
        val safeWidth = surfaceWidth.coerceAtLeast(1)
        val safeHeight = surfaceHeight.coerceAtLeast(1)

        if (isSessionActive()) {
            if (selectedVideoSource != settings.source || videoPaused) return false
            attachPreview(surface, safeWidth, safeHeight)
            return true
        }

        if (sessionPrepared) {
            if (selectedVideoSource != settings.source || videoPaused) return false
            attachPreview(surface, safeWidth, safeHeight)
            return true
        }

        if (!settings.source.usesCamera) return false

        val requiredCount = outputCount.coerceAtLeast(1)
        val requested = settings.previewConfiguration()
        if (destinationCount != requiredCount || preparedPreview != requested) {
            clearPreview()
            multiStream.release()
            destinationCount = requiredCount
            initializeStream(requiredCount)
            applyVideoSettings(settings)
            multiStream.changeVideoSource(createVideoSource(settings.source, null))
            multiStream.getGlInterface().setAspectRatioMode(AspectRatioMode.Fill)
            if (!prepareVideoEncoder()) return false
            preparedPreview = requested
        }

        attachPreview(surface, safeWidth, safeHeight)
        return true
    }

    @Synchronized
    fun detachPreview(surface: Surface) {
        if (previewSurface != surface) return
        if (::multiStream.isInitialized && multiStream.isOnPreview) {
            runCatching { multiStream.stopPreview() }
        }
        previewSurface = null
    }

    @Synchronized
    fun clearPreview() {
        if (::multiStream.isInitialized && multiStream.isOnPreview) {
            runCatching { multiStream.stopPreview() }
        }
        previewSurface = null
    }

    private fun attachPreview(surface: Surface, width: Int, height: Int) {
        multiStream.getGlInterface().apply {
            setAspectRatioMode(
                if (selectedVideoSource.usesCamera) AspectRatioMode.Fill else AspectRatioMode.Adjust,
            )
            setPreviewIsPortrait(isPortraitSurface(width, height))
        }
        if (multiStream.isOnPreview && previewSurface != surface) {
            multiStream.stopPreview()
        }
        if (!multiStream.isOnPreview) {
            multiStream.startPreview(surface, width, height)
        } else {
            multiStream.getGlInterface().setPreviewResolution(width, height)
        }
        previewSurface = surface
        applyCameraOrientation()
    }

    private fun VideoSettings.previewConfiguration() = PreviewConfiguration(
        source = source,
        width = resolution.width,
        height = resolution.height,
        fps = fps,
        bitrate = bitrate,
    )

    private fun applyVideoSettings(videoSettings: VideoSettings) {
        videoConfig = VideoConfig(
            width = videoSettings.resolution.width,
            height = videoSettings.resolution.height,
            fps = videoSettings.fps,
            bitrate = videoSettings.bitrate,
        )
        selectedVideoSource = videoSettings.source
        pauseImageUri = videoSettings.pauseImageUri
    }

    private fun applySettings(videoSettings: VideoSettings, audioSettings: AudioSettings) {
        applyVideoSettings(videoSettings)
        this.audioConfig = AudioConfig(
            sampleRate = audioSettings.sampleRate,
            isStereo = audioSettings.stereo,
            bitrate = audioSettings.bitrate,
        )
        this.micEnabled = audioSettings.enableMicrophone
        this.systemAudioEnabled = audioSettings.enableSystemAudio
        Log.i(TAG, "Settings applied: ${videoSettings.resolution.label} ${videoSettings.fps}fps, mic=$micEnabled, sysAudio=$systemAudioEnabled")
    }

    /**
     * Configures the stream with the granted MediaProjection.
     *
     * Sets up the correct audio source based on settings:
     * - mic + system → MixAudioSource (both combined)
     * - mic only → MicrophoneSource
     * - system only → InternalAudioSource
     * - neither → SilenceAudioSource
     *
     * @param resultCode The result code from the permission activity.
     * @param data The intent data from the permission activity.
     * @return true if the stream was successfully prepared.
     */
    @Synchronized
    fun prepareStream(
        resultCode: Int?,
        data: Intent?,
        videoSettings: VideoSettings,
        audioSettings: AudioSettings,
    ): Boolean {
        if (isRecording()) {
            sessionPrepared = true
            return true
        }
        sessionPrepared = false
        val canReusePreview = multiStream.isOnPreview &&
            preparedPreview == videoSettings.previewConfiguration()
        applySettings(videoSettings, audioSettings)
        applyCameraOrientation()
        val needsProjection = selectedVideoSource == VideoSource.SCREEN ||
            (systemAudioEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        if (needsProjection && (resultCode == null || data == null)) {
            Log.e(TAG, "MediaProjection permission is required for the selected sources")
            return false
        }

        startForegroundNotification(
            usesMediaProjection = needsProjection,
            usesCamera = selectedVideoSource.usesCamera,
            usesMicrophone = micEnabled,
        )
        if (multiStream.isStreaming) stopStream()
        closeScreenSource()
        clearMediaProjection()
        val projection = if (needsProjection) {
            mediaProjectionManager.getMediaProjection(resultCode!!, data!!)
                ?: run {
                    Log.e(TAG, "Failed to obtain MediaProjection")
                    return false
                }
        } else null
        installMediaProjection(projection)

        return try {
            if (!canReusePreview) {
                clearPreview()
                multiStream.changeVideoSource(createVideoSource(selectedVideoSource, projection))
            }
            configureAudioSource(projection)
            videoPaused = false
            val videoPrepared = canReusePreview || prepareVideoEncoder()
            val prepared = videoPrepared && multiStream.prepareAudio(
                audioConfig.sampleRate,
                audioConfig.isStereo,
                audioConfig.bitrate,
            )
            sessionPrepared = prepared
            prepared
        } catch (error: Exception) {
            Log.e(TAG, "Failed to prepare stream", error)
            false
        }
    }

    private fun createVideoSource(
        source: VideoSource,
        projection: MediaProjection?,
    ): EncoderVideoSource =
        when (source) {
            VideoSource.SCREEN -> reusableScreenSource(
                requireNotNull(projection) { "Screen capture permission is missing" },
            )
            VideoSource.BACK_CAMERA -> Camera2Source(applicationContext)
            VideoSource.FRONT_CAMERA -> Camera2Source(applicationContext).apply { switchCamera() }
        }

    private fun reusableScreenSource(projection: MediaProjection): ReusableScreenSource {
        screenSource?.takeIf { it.belongsTo(projection) }?.let { return it }
        closeScreenSource()
        return ReusableScreenSource(applicationContext, projection) {
            onMediaProjectionStopped(projection)
        }.also { screenSource = it }
    }

    @Synchronized
    private fun onMediaProjectionStopped(projection: MediaProjection) {
        if (mediaProjection !== projection) return

        val sessionRequiresProjection =
            selectedVideoSource == VideoSource.SCREEN ||
                systemAudioEnabled

        mediaProjection = null
        mediaProjectionCallback = null
        screenSource = null

        if (!sessionRequiresProjection) return

        val streamCb = connectionCallback
        val recCb = recordingCallback
        val wasStreaming = isStreaming()
        val handle = stopMuxerAndDetachHandle()

        if (handle == null) {
            if (activeFinalizationCount > 0) {
                resetCaptureStateForPendingFinalizationLocked()
            } else {
                finishSession()
            }
        } else {
            resetCaptureStateForPendingFinalizationLocked()
            finalizeDetachedHandleAsync(
                handle = handle,
                callback = recCb,
                reason = "Screen capture permission ended",
                isError = true,
            )
        }

        if (wasStreaming) {
            streamCb?.onConnectionFailed("Screen capture permission ended")
        }
    }

    private fun installMediaProjection(projection: MediaProjection?) {
        mediaProjection = projection

        if (projection == null) return

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                onMediaProjectionStopped(projection)
            }
        }

        mediaProjectionCallback = callback
        projection.registerCallback(
            callback,
            projectionCallbackHandler,
        )
    }

    private fun clearMediaProjection() {
        val projection = mediaProjection
        val callback = mediaProjectionCallback

        // Clear references before stop() so an asynchronously delivered callback
        // is treated as intentional cleanup.
        mediaProjection = null
        mediaProjectionCallback = null

        if (projection != null && callback != null) {
            runCatching {
                projection.unregisterCallback(callback)
            }
        }

        if (projection != null) {
            runCatching {
                projection.stop()
            }
        }
    }

    private fun closeScreenSource() {
        screenSource?.close()
        screenSource = null
    }

    /**
     * Selects and applies the correct audio source based on mic/system audio settings.
     *
     * This is where the magic happens:
     * - MixAudioSource captures both mic + system audio simultaneously
     * - InternalAudioSource captures only system/app audio
     * - MicrophoneSource captures only mic
     * - SilenceAudioSource for silent streams (keeps audio track ready for live toggles)
     *
     * Both InternalAudioSource and MixAudioSource require a MediaProjection reference.
     */
    private fun configureAudioSource(projection: MediaProjection?) {
        if (systemAudioEnabled && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Log.w(TAG, "System audio capture requires Android 10; continuing without it")
            multiStream.changeAudioSource(
                if (micEnabled) MicrophoneSource() else SilenceAudioSource(),
            )
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            configureModernAudioSource(projection)
            return
        }

        multiStream.changeAudioSource(if (micEnabled) MicrophoneSource() else SilenceAudioSource())
    }

    @SuppressLint("NewApi")
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun configureModernAudioSource(projection: MediaProjection?) {
        val audioSource = when {
            micEnabled && systemAudioEnabled -> {
                Log.i(TAG, "Audio source: MixAudioSource (mic + system)")
                MixAudioSource(requireNotNull(projection), null)
            }
            systemAudioEnabled -> {
                Log.i(TAG, "Audio source: InternalAudioSource (system only)")
                InternalAudioSource(requireNotNull(projection), null)
            }
            micEnabled -> {
                Log.i(TAG, "Audio source: MicrophoneSource (mic only)")
                MicrophoneSource()
            }
            else -> {
                Log.i(TAG, "Audio source: SilenceAudioSource (silent audio track)")
                SilenceAudioSource()
            }
        }

        multiStream.changeAudioSource(audioSource)
    }

    /** Replaces live video with a local image while audio and RTMP stay connected. */
    @Synchronized
    fun pauseVideo(): Boolean {
        if (!isSessionActive() || videoPaused) return false
        var filterApplied = false
        return runCatching {
            val (canvasWidth, canvasHeight) = encodedVideoDimensions()
            val bitmap = PauseSlateFactory(applicationContext).create(
                pauseImageUri?.let(Uri::parse),
                canvasWidth,
                canvasHeight,
            )
            val pauseFilter = ImageObjectFilterRender().apply {
                setImage(bitmap)
                setScale(100f, 100f)
                setPosition(TranslateTo.CENTER)
            }
            multiStream.getGlInterface().setFilter(pauseFilter)
            filterApplied = true
            multiStream.requestKeyframe()
            videoPaused = true
            updateNotification(activeNotificationText())
            true
        }.getOrElse { error ->
            Log.e(TAG, "Failed to display pause image", error)
            if (filterApplied) multiStream.getGlInterface().clearFilters()
            false
        }
    }

    /** Restores the selected screen or camera source without reconnecting RTMP. */
    @Synchronized
    fun resumeVideo(): Boolean {
        if (!isSessionActive() || !videoPaused) return false
        return runCatching {
            multiStream.getGlInterface().clearFilters()
            applyCameraOrientation()
            multiStream.requestKeyframe()
            videoPaused = false
            updateNotification(activeNotificationText())
            true
        }.getOrElse { error ->
            Log.e(TAG, "Failed to restore video source", error)
            false
        }
    }

    /**
     * Begins RTMP streaming to every configured endpoint using one encoder.
     *
     * Endpoint order maps to RootEncoder's indexed RTMP clients.
     */
    @Synchronized
    fun startStreams(endpoints: List<String>): Boolean {
        require(endpoints.size == destinationCount) {
            "Expected $destinationCount destinations, got ${endpoints.size}"
        }
        val startedIndices = mutableListOf<Int>()
        return runCatching {
            endpoints.forEachIndexed { index, endpoint ->
                Log.i(TAG, "Starting RTMP destination ${index + 1}/$destinationCount (key redacted)")
                multiStream.startStream(MultiType.RTMP, index, endpoint)
                startedIndices.add(index)
            }
            true
        }.getOrElse { error ->
            Log.e(TAG, "Failed to start streams, rolling back", error)
            startedIndices.forEach { index ->
                runCatching { multiStream.stopStream(MultiType.RTMP, index) }
            }
            false
        }
    }

    /** Stops the active RTMP stream. */
    @Synchronized
    fun stopStream() {
        if (::multiStream.isInitialized && multiStream.isStreaming) {
            Log.i(TAG, "Stopping stream")
            stopAllOutputs(
                outputCount = destinationCount,
                stopOutput = { index -> multiStream.stopStream(MultiType.RTMP, index) },
                isSessionStreaming = { multiStream.isStreaming },
                stopSession = { multiStream.stopStream() },
            )
        }
        if (!hasActiveRecordingWork()) videoPaused = false
    }

    @Synchronized
    fun stopStreamOnly() {
        stopStream()
        outputs.endCurrentAttempt()
        statusRouter.clear()
        if (shouldFinishSessionLocked()) {
            finishSession()
        } else {
            updateNotification(activeNotificationText())
        }
    }

    @Synchronized
    fun startLocalRecording(
        resultCode: Int?,
        data: Intent?,
        videoSettings: VideoSettings,
        audioSettings: AudioSettings,
        enabledDestinationCount: Int,
    ): String? {
        cancelPendingForegroundStart = false
        if (hasActiveRecordingWork()) return "Recording is already active"
        lastRecordingOutcome = null
        retryPendingPublicationsAsync()
        val handle = LocalRecordingStorage.openRecordingHandle(
            applicationContext,
            videoSettings.recordingFolderUri,
        ).getOrElse { error ->
            if (!isStreaming()) finishSession()
            return error.message ?: "Could not open recording destination"
        }

        if (!isStreaming()) {
            configureDestinations(enabledDestinationCount.coerceAtLeast(1))
            val prepared = try {
                prepareStream(resultCode, data, videoSettings, audioSettings)
            } catch (error: Exception) {
                Log.e(TAG, "Failed to prepare capture source", error)
                false
            }
            if (!prepared) {
                cleanupDetachedHandleInBackground(handle)
                finishSession()
                return "Failed to prepare capture source"
            }
        }

        synchronized(recordingHandleLock) {
            activeRecordingHandle = handle
        }
        recordingStartedAtMs = 0L
        recordingNotice = null
        recordController.setPendingFileDescriptor(handle.fileDescriptor)
        recordController.setOnFirstSampleWritten {
            markHandleMuxedIfCurrent(handle)
        }
        val listener = object : RecordController.Listener {
            override fun onStatusChange(status: RecordController.Status) {
                if (status == RecordController.Status.RECORDING) {
                    projectionCallbackHandler.post {
                        handleRecorderStarted(handle)
                    }
                }
            }

            override fun onError(e: Exception?) {
                projectionCallbackHandler.post {
                    handleRecorderError(handle, e?.message ?: "Local recording failed")
                }
            }
        }

        return runCatching {
            multiStream.startRecord(handle.filePath, listener = listener)
            multiStream.requestKeyframe()
            scheduleStorageCheck()
            updateNotification(activeNotificationText())
            null
        }.getOrElse { error ->
            Log.e(TAG, "Failed to start local recording", error)
            recordController.setPendingFileDescriptor(null)
            recordController.setOnFirstSampleWritten(null)
            synchronized(recordingHandleLock) {
                if (activeRecordingHandle === handle) {
                    activeRecordingHandle = null
                }
            }
            recordingStartedAtMs = 0L
            recordingNotice = null
            cleanupDetachedHandleInBackground(handle)
            if (!isStreaming()) finishSession()
            error.message ?: "Failed to start local recording"
        }
    }

    @Synchronized
    fun stopLocalRecording(
        reason: String? = null,
        isError: Boolean = false,
    ) {
        projectionCallbackHandler.removeCallbacks(storageCheckRunnable)
        val recCb = recordingCallback
        val handle = stopMuxerAndDetachHandle()
        if (handle == null) {
            lastRecordingOutcome = CompletedRecordingOutcome(
                saved = false,
                isError = isError,
                message = reason,
                partialSaved = false,
            )
            if (shouldFinishSessionLocked()) {
                finishSession()
            } else {
                updateNotification(activeNotificationText())
            }
            if (isError) {
                recCb?.onRecordingError(reason ?: "Local recording failed", false)
            } else {
                recCb?.onRecordingStopped(false, reason)
            }
            return
        }

        if (!isStreaming()) {
            releaseCaptureForPendingFinalizationLocked()
        }
        finalizeDetachedHandleAsync(
            handle = handle,
            callback = recCb,
            reason = reason,
            isError = isError,
        )
    }

    private fun stopMuxerAndDetachHandle(): LocalRecordingHandle? {
        recordController.setPendingFileDescriptor(null)
        recordController.setOnFirstSampleWritten(null)
        if (::multiStream.isInitialized && multiStream.isRecording) {
            runCatching { multiStream.stopRecord() }
                .onFailure { Log.e(TAG, "Failed to stop recorder cleanly", it) }
        }
        recordingStartedAtMs = 0L
        recordingNotice = null
        return synchronized(recordingHandleLock) {
            activeRecordingHandle.also { activeRecordingHandle = null }
        }
    }

    private fun cleanupDetachedHandleInBackground(handle: LocalRecordingHandle) {
        val appCtx = applicationContext
        val queue = if (::pendingPublications.isInitialized) pendingPublications else null
        publicationScope.launch {
            runCatching {
                LocalRecordingStorage.finalizeRecordingHandle(appCtx, handle)
            }.onSuccess { result ->
                queue?.recordIfFailed(result)
            }
        }
    }

    private fun resetCaptureStateForPendingFinalizationLocked() {
        stopStream()
        if (::multiStream.isInitialized && multiStream.isOnPreview) {
            runCatching { multiStream.stopPreview() }
        }
        previewSurface = null
        preparedPreview = null
        sessionPrepared = false
        videoPaused = false
        connectionCallback = null
        statusRouter.clear()
        outputs.endCurrentAttempt()
    }

    private fun releaseCaptureForPendingFinalizationLocked() {
        if (::multiStream.isInitialized && multiStream.isOnPreview) {
            runCatching { multiStream.stopPreview() }
        }
        closeScreenSource()
        clearMediaProjection()
        previewSurface = null
        preparedPreview = null
        sessionPrepared = false
        videoPaused = false
        updateNotification("Saving recording…")
    }

    private fun finalizeDetachedHandleAsync(
        handle: LocalRecordingHandle,
        callback: LocalRecordingListener?,
        reason: String?,
        isError: Boolean,
    ) {
        activeFinalizationCount += 1
        val appCtx = applicationContext
        val queue = if (::pendingPublications.isInitialized) pendingPublications else null
        publicationScope.launch {
            val result = try {
                LocalRecordingStorage.finalizeRecordingHandle(appCtx, handle)
            } catch (error: Throwable) {
                Log.e(TAG, "Unexpected error finalizing local recording", error)
                FinalizeResult.FinalizationFailed(error.message ?: "Local recording failed")
            }
            queue?.recordIfFailed(result)
            projectionCallbackHandler.post {
                onHandleFinalizedOnMain(
                    result = result,
                    callback = callback,
                    reason = reason,
                    isError = isError,
                )
            }
        }
    }

    @Synchronized
    private fun onHandleFinalizedOnMain(
        result: FinalizeResult,
        callback: LocalRecordingListener?,
        reason: String?,
        isError: Boolean,
    ) {
        activeFinalizationCount = (activeFinalizationCount - 1).coerceAtLeast(0)
        val outcome = LocalRecordingStorage.resolveTerminalOutcome(result, reason, isError)
        lastRecordingOutcome = when (outcome) {
            is TerminalRecordingOutcome.Stopped -> CompletedRecordingOutcome(
                saved = outcome.saved,
                isError = false,
                message = outcome.message,
                partialSaved = false,
            )
            is TerminalRecordingOutcome.Error -> CompletedRecordingOutcome(
                saved = false,
                isError = true,
                message = outcome.message,
                partialSaved = outcome.partialSaved,
            )
        }
        val targetCallback = recordingCallback ?: callback
        if (serviceDestroyed) {
            deliverTerminalRecordingCallback(
                callback = targetCallback,
                result = result,
                reason = reason,
                isError = isError,
            )
            return
        }
        if (shouldFinishSessionLocked()) {
            finishSession()
        } else {
            updateNotification(activeNotificationText())
        }
        deliverTerminalRecordingCallback(
            callback = targetCallback,
            result = result,
            reason = reason,
            isError = isError,
        )
    }

    private fun retryPendingPublicationsAsync() {
        if (!::pendingPublications.isInitialized) return
        val appCtx = applicationContext
        val queue = pendingPublications
        val canPruneOrphans = !hasActiveRecordingWork()
        publicationScope.launch {
            retryPendingPublicationsInWorker(appContext = appCtx, queue = queue, forHandle = null)
            if (canPruneOrphans) {
                LocalRecordingStorage.cleanupOrphanedStagingFiles(appCtx, queue.snapshotPending())
            }
        }
    }

    private fun retryPendingPublicationsInWorker(
        appContext: Context,
        queue: PendingPublicationQueue?,
        forHandle: LocalRecordingHandle?,
    ): FinalizeResult? {
        queue ?: return null
        val toRetry = queue.acquireRetryBatch()
        var targetOutcome: FinalizeResult? = null
        toRetry.forEach { pending ->
            var remove = false
            try {
                val result = LocalRecordingStorage.publishRecordingHandle(appContext, pending)
                remove = result is FinalizeResult.Saved ||
                    result is FinalizeResult.FinalizationFailed ||
                    result is FinalizeResult.Discarded
                if (forHandle != null && pending === forHandle) {
                    targetOutcome = result
                }
            } finally {
                queue.finishRetry(pending, remove = remove)
            }
        }
        return targetOutcome
    }

    private fun markHandleMuxedIfCurrent(handle: LocalRecordingHandle) {
        synchronized(recordingHandleLock) {
            if (activeRecordingHandle === handle) {
                handle.hasMuxedFrames = true
            }
        }
    }

    @Synchronized
    private fun handleRecorderStarted(handle: LocalRecordingHandle) {
        val isCurrent = synchronized(recordingHandleLock) { activeRecordingHandle === handle }
        if (!isCurrent) return
        val notice = if (handle.storageCheckUnmeasured) {
            LocalRecordingStorage.UNMEASURED_STORAGE_NOTICE
        } else {
            null
        }
        if (recordingStartedAtMs == 0L) {
            recordingStartedAtMs = System.currentTimeMillis()
        }
        recordingNotice = notice
        recordingCallback?.onRecordingStarted(notice)
        updateActiveNotification()
    }

    @Synchronized
    private fun handleRecorderError(handle: LocalRecordingHandle, message: String) {
        val isCurrent = synchronized(recordingHandleLock) { activeRecordingHandle === handle }
        if (!isCurrent) return
        stopLocalRecording(reason = message, isError = true)
    }

    @Synchronized
    private fun checkActiveRecordingStorage() {
        val handle = synchronized(recordingHandleLock) { activeRecordingHandle } ?: return
        if (!isRecording()) return
        val appCtx = applicationContext
        serviceScope.launch {
            val storageCheck = LocalRecordingStorage.checkActiveRecordingStorage(appCtx, handle)
            projectionCallbackHandler.post {
                onStorageCheckCompleted(handle, storageCheck)
            }
        }
    }

    @Synchronized
    private fun onStorageCheckCompleted(
        handle: LocalRecordingHandle,
        storageCheck: StorageCheck,
    ) {
        val isCurrent = synchronized(recordingHandleLock) { activeRecordingHandle === handle }
        if (!isCurrent || !isRecording()) return
        if (!RecordingPolicy.hasSufficientSpaceWhileRecording(storageCheck)) {
            stopLocalRecording(
                reason = LocalRecordingStorage.LOW_STORAGE_REASON,
                isError = true,
            )
            return
        }
        scheduleStorageCheck()
    }

    private fun scheduleStorageCheck() {
        projectionCallbackHandler.removeCallbacks(storageCheckRunnable)
        projectionCallbackHandler.postDelayed(storageCheckRunnable, STORAGE_CHECK_INTERVAL_MS)
    }

    private fun deliverTerminalRecordingCallback(
        callback: LocalRecordingListener?,
        result: FinalizeResult,
        reason: String?,
        isError: Boolean,
    ) {
        callback ?: return
        when (val outcome = LocalRecordingStorage.resolveTerminalOutcome(result, reason, isError)) {
            is TerminalRecordingOutcome.Stopped -> callback.onRecordingStopped(outcome.saved, outcome.message)
            is TerminalRecordingOutcome.Error -> callback.onRecordingError(outcome.message, outcome.partialSaved)
        }
    }

    /** Reconfigures the audio source during an active stream without reconnecting RTMP. */
    @Synchronized
    fun updateLiveAudio(
        enableMicrophone: Boolean,
        enableSystemAudio: Boolean,
        resultCode: Int? = null,
        data: Intent? = null,
    ): Boolean {
        if (!::multiStream.isInitialized || !isSessionActive()) {
            return false
        }

        val previousMicrophone = micEnabled
        val previousSystemAudio = systemAudioEnabled
        var createdProjection = false

        return runCatching {
            if (
                enableSystemAudio &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                mediaProjection == null
            ) {
                require(resultCode != null && data != null) {
                    "Screen capture permission is required for system audio"
                }

                startForegroundNotification(
                    usesMediaProjection = true,
                    usesCamera = selectedVideoSource.usesCamera,
                    usesMicrophone = enableMicrophone,
                )

                val projection =
                    mediaProjectionManager.getMediaProjection(resultCode, data)
                        ?: error("Failed to obtain screen capture permission")

                installMediaProjection(projection)
                createdProjection = true
            }

            startForegroundNotification(
                usesMediaProjection = mediaProjection != null,
                usesCamera = selectedVideoSource.usesCamera,
                usesMicrophone = enableMicrophone,
            )

            micEnabled = enableMicrophone
            systemAudioEnabled = enableSystemAudio

            configureAudioSource(mediaProjection)

            updateNotification(activeNotificationText())

            true
        }.getOrElse { error ->
            Log.e(TAG, "Failed to update live audio", error)

            micEnabled = previousMicrophone
            systemAudioEnabled = previousSystemAudio

            if (createdProjection) {
                clearMediaProjection()
            }

            runCatching {
                configureAudioSource(mediaProjection)
            }.onFailure { rollbackError ->
                Log.e(TAG, "Failed to restore previous audio source", rollbackError)
            }

            startForegroundNotification(
                usesMediaProjection = mediaProjection != null,
                usesCamera = selectedVideoSource.usesCamera,
                usesMicrophone = previousMicrophone,
            )

            false
        }
    }

    /** Whether the current session already holds reusable screen-capture consent. */
    @Synchronized
    fun hasMediaProjection(): Boolean = mediaProjection != null

    /**
     * Changes the full-frame source without rebuilding the encoder or RTMP
     * clients. Calls are serialized so rapid taps cannot overlap camera and
     * MediaProjection transitions.
     */
    @Synchronized
    fun switchVideoSource(
        source: VideoSource,
        resultCode: Int? = null,
        data: Intent? = null,
    ): Boolean {
        if (!isSessionActive()) return false
        if (source == selectedVideoSource) return true

        val previousSource = selectedVideoSource
        val previousProjection = mediaProjection
        var createdProjection: MediaProjection? = null
        return runCatching {
            if (source == VideoSource.SCREEN && mediaProjection == null) {
                require(resultCode != null && data != null) {
                    "Screen capture permission is required"
                }
                startForegroundNotification(
                    usesMediaProjection = true,
                    usesCamera = previousSource.usesCamera,
                    usesMicrophone = micEnabled,
                )
                createdProjection = mediaProjectionManager.getMediaProjection(resultCode, data)
                    ?: error("Failed to obtain screen capture")
                installMediaProjection(createdProjection)
            }
            if (source.usesCamera) {
                startForegroundNotification(
                    usesMediaProjection = mediaProjection != null,
                    usesCamera = true,
                    usesMicrophone = micEnabled,
                )
            }

            selectedVideoSource = source
            multiStream.changeVideoSource(createVideoSource(source, mediaProjection))
            multiStream.requestKeyframe()
            applyCameraOrientation()
            multiStream.getGlInterface().setAspectRatioMode(
                if (source.usesCamera) AspectRatioMode.Fill else AspectRatioMode.Adjust,
            )
            startForegroundNotification(
                usesMediaProjection = mediaProjection != null,
                usesCamera = source.usesCamera,
                usesMicrophone = micEnabled,
            )
            updateNotification(activeNotificationText())
            true
        }.getOrElse { error ->
            Log.e(TAG, "Failed to switch video source", error)
            selectedVideoSource = previousSource
            if (createdProjection != null && previousProjection == null) {
                closeScreenSource()
                clearMediaProjection()
            }
            runCatching {
                multiStream.changeVideoSource(
                    createVideoSource(previousSource, previousProjection),
                )
                multiStream.requestKeyframe()
            }.onFailure { rollbackError ->
                Log.e(TAG, "Failed to restore the previous video source", rollbackError)
            }
            applyCameraOrientation()
            startForegroundNotification(
                usesMediaProjection = previousProjection != null,
                usesCamera = previousSource.usesCamera,
                usesMicrophone = micEnabled,
            )
            false
        }
    }

    /** Ends a session and releases projection/audio data while keeping a bound preview host usable. */
    @Synchronized
    fun finishSession() {
        projectionCallbackHandler.removeCallbacks(storageCheckRunnable)
        if (foregroundStartPending) {
            cancelPendingForegroundStart = true
        }
        val detachedHandle = stopMuxerAndDetachHandle()
        if (detachedHandle != null) {
            cleanupDetachedHandleInBackground(detachedHandle)
        }
        stopStream()
        if (multiStream.isOnPreview) runCatching { multiStream.stopPreview() }
        multiStream.release()
        closeScreenSource()
        clearMediaProjection()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        previewSurface = null
        preparedPreview = null
        sessionPrepared = false
        videoPaused = false
        connectionCallback = null
        recordingCallback = null
        statusRouter.clear()
        destinationCount = 1
        initializeStream(destinationCount)
        stopSelf()
    }

    /**
     * Releases capture, audio, projection, and foreground state after every output of
     * [pipeline] ended on its own. Tied to that pipeline rather than to the encoder's
     * streaming flag: if Stop, MediaProjection revocation, or a new session already
     * replaced the pipeline, the session that owned it is gone and nothing is done.
     */
    @Synchronized
    private fun finishSessionIfCurrent(pipeline: OutputSessionTracker.Pipeline) {
        if (!outputs.isCurrent(pipeline)) return
        if (hasActiveRecordingWork()) {
            stopStreamOnly()
        } else {
            finishSession()
        }
    }

    /** Whether the stream is currently publishing. */
    @Synchronized
    fun isStreaming(): Boolean = ::multiStream.isInitialized && multiStream.isStreaming

    @Synchronized
    fun isRecording(): Boolean = ::multiStream.isInitialized && multiStream.isRecording

    @Synchronized
    fun hasActiveRecordingWork(): Boolean =
        isRecording() ||
            synchronized(recordingHandleLock) { activeRecordingHandle != null } ||
            activeFinalizationCount > 0

    @Synchronized
    fun isSessionActive(): Boolean = isStreaming() || isRecording()

    @Synchronized
    fun currentSessionSnapshot(): SessionSnapshot {
        val recHandle = synchronized(recordingHandleLock) { activeRecordingHandle }
        val recState = when {
            recHandle != null && recordingStartedAtMs > 0L -> RecordingState.RECORDING
            recHandle != null || isRecording() -> RecordingState.STARTING
            activeFinalizationCount > 0 -> RecordingState.SAVING
            else -> RecordingState.IDLE
        }
        return SessionSnapshot(
            isStreaming = isStreaming(),
            recordingState = recState,
            recordingStartedAtMs = recordingStartedAtMs,
            recordingNotice = recordingNotice,
            isVideoPaused = videoPaused,
            lastRecordingOutcome = lastRecordingOutcome,
        )
    }

    private fun shouldFinishSessionLocked(): Boolean =
        RecordingPolicy.shouldFinishSession(isStreaming(), hasActiveRecordingWork())

    /** Releases preparation resources when startup fails before RTMP begins. */
    @Synchronized
    fun abortPreparation() {
        if (hasActiveRecordingWork()) {
            stopStreamOnly()
        } else {
            finishSession()
        }
    }

    private fun initializeStream(count: Int) {
        preparedPreview = null
        multiStream = MultiStream(
            baseContext,
            outputs.startGeneration(count),
            null,
            null,
            null,
            NoVideoSource(),
            SilenceAudioSource(),
        ).apply {
            setRecordController(recordController)
            getGlInterface().setForceRender(true, 15)
        }
    }

    private fun updateActiveNotification() {
        if (isSessionActive()) updateNotification(activeNotificationText())
    }

    private fun activeNotificationText(): String = when {
        isStreaming() && isRecording() && videoPaused -> "Video hidden — streaming and recording…"
        isStreaming() && isRecording() -> "Streaming and recording…"
        isStreaming() && videoPaused -> "Video hidden — stream remains live"
        isStreaming() -> "Streaming in progress…"
        isRecording() && videoPaused -> "Video hidden — recording locally…"
        isRecording() -> "Recording locally…"
        activeFinalizationCount > 0 -> "Saving recording…"
        else -> "Preparing stream…"
    }

    private fun prepareVideoEncoder(): Boolean = try {
        multiStream.getGlInterface().setAspectRatioMode(
            if (selectedVideoSource.usesCamera) {
                AspectRatioMode.Fill
            } else {
                AspectRatioMode.Adjust
            },
        )
    
        val prepared = multiStream.prepareVideo(
            videoConfig.width,
            videoConfig.height,
            videoConfig.bitrate,
            fps = videoConfig.fps,
            rotation = 0,
        )
    
        if (prepared) {
            applyCameraOrientation()
        }
    
        prepared
    } catch (error: IllegalArgumentException) {
        Log.e(TAG, "Failed to prepare video encoder", error)
        false
    }

    @Synchronized
    private fun onPhysicalOrientationChanged(orientation: PhysicalOrientation) {
        if (!::multiStream.isInitialized || !selectedVideoSource.usesCamera) return
        applyCameraOrientation(orientation)
    }

    private fun applyCameraOrientation(
        orientation: PhysicalOrientation = physicalOrientationTracker.current,
    ) {
        if (!selectedVideoSource.usesCamera || !::multiStream.isInitialized) return

        multiStream.getGlInterface().apply {
            // Keeps the encoded camera image upright.
            setCameraOrientation(orientation.degrees)

            // Keep this preview workaround unchanged.
            setPreviewRotation((360 - orientation.degrees) % 360)

            // Changes only the stream viewport.
            // Do not derive this from encoder rotation or preview dimensions.
            setStreamIsPortrait(orientation.isPortrait)
        }
    }

    private fun encodedVideoDimensions(): Pair<Int, Int> =
        videoConfig.width to videoConfig.height

    // --- Notification ---

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Ogh Streaming",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Active streaming notification"
            }
            notificationManager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String) = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Ogh")
            .setContentText(text)
            .setSmallIcon(R.mipmap.ic_notification)
            .setSilent(true)
            .setOngoing(true)
            .build()

    @SuppressLint("InlinedApi") // ServiceCompat ignores service-type bits before Android 10.
    private fun startForegroundNotification(
        usesMediaProjection: Boolean,
        usesCamera: Boolean,
        usesMicrophone: Boolean,
    ) {
        val notification = buildNotification("Preparing stream…")

        val foregroundServiceType =
            (if (usesMediaProjection) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0) or
                (if (usesCamera) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0) or
                (if (usesMicrophone) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            foregroundServiceType,
        )
    }

    private fun updateNotification(text: String) {
        notificationManager?.notify(NOTIFICATION_ID, buildNotification(text))
    }
}
