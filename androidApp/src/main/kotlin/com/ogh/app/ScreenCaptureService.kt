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
import com.pedro.encoder.input.sources.audio.NoAudioSource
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
import com.ogh.shared.domain.StorageCheck
import com.ogh.shared.domain.VideoConfig
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import com.pedro.library.base.recording.RecordController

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
 * - mic OFF + system OFF → NoAudioSource (silent stream)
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
    private var activeRecordingHandle: LocalRecordingHandle? = null
    private var pendingPublicationHandle: LocalRecordingHandle? = null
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
        startForegroundNotification(
            usesMediaProjection = intent?.getBooleanExtra(EXTRA_USES_MEDIA_PROJECTION, false) == true,
            usesCamera = intent?.getBooleanExtra(EXTRA_USES_CAMERA, false) == true,
            usesMicrophone = intent?.getBooleanExtra(EXTRA_USES_MICROPHONE, false) == true,
        )
        // A MediaProjection grant cannot be recreated after process death.
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onUnbind(intent: Intent?): Boolean {
        if (!isSessionActive()) clearPreview()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.i(TAG, "Service destroyed — releasing resources")
        instance = null
        if (::physicalOrientationTracker.isInitialized) physicalOrientationTracker.stop()
        releasePipeline()
    }

    private fun releasePipeline() {
        projectionCallbackHandler.removeCallbacks(storageCheckRunnable)
        val recCb = recordingCallback
        val wasRecording = isRecording() || activeRecordingHandle != null
        val finalizeResult = stopRecordAndFinalize()
        retryPendingPublication()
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
        if (wasRecording) {
            deliverTerminalRecordingCallback(
                callback = recCb,
                result = finalizeResult,
                reason = null,
                isError = false,
            )
        }
    }

    // --- Public API for ViewModel/Activity ---

    /** Rebuilds the publisher for the exact number of enabled RTMP destinations. */
    @Synchronized
    fun configureDestinations(count: Int): Boolean {
        require(count > 0) { "At least one destination is required" }
        // A pipeline whose outputs have all ended belongs to the session that just
        // failed; its release is tied to that pipeline, so a new session gets a new one.
        if (outputs.canReuseCurrent(count)) return true
        if (isRecording()) return false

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
     * - neither → NoAudioSource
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
        val wasRecording = isRecording() || activeRecordingHandle != null

        val finalizeResult = stopRecordAndFinalize()
        finishSession()

        if (wasStreaming) {
            streamCb?.onConnectionFailed("Screen capture permission ended")
        }
        if (wasRecording) {
            deliverTerminalRecordingCallback(
                callback = recCb,
                result = finalizeResult,
                reason = "Screen capture permission ended",
                isError = true,
            )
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
     * - NoAudioSource for silent streams
     *
     * Both InternalAudioSource and MixAudioSource require a MediaProjection reference.
     */
    private fun configureAudioSource(projection: MediaProjection?) {
        if (systemAudioEnabled && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Log.w(TAG, "System audio capture requires Android 10; continuing without it")
            multiStream.changeAudioSource(
                if (micEnabled) MicrophoneSource() else NoAudioSource(),
            )
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            configureModernAudioSource(projection)
            return
        }

        multiStream.changeAudioSource(if (micEnabled) MicrophoneSource() else NoAudioSource())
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
                Log.i(TAG, "Audio source: NoAudioSource (silent)")
                NoAudioSource()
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
        if (!isRecording()) videoPaused = false
    }

    @Synchronized
    fun stopStreamOnly() {
        stopStream()
        statusRouter.clear()
        if (RecordingPolicy.shouldFinishSession(isStreaming(), isRecording())) {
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
        if (isRecording() || activeRecordingHandle != null) return "Recording is already active"
        retryPendingPublication()
        val handle = LocalRecordingStorage.openRecordingHandle(
            applicationContext,
            videoSettings.recordingFolderUri,
        ).getOrElse { error ->
            return error.message ?: "Could not open recording destination"
        }

        if (!isStreaming()) {
            configureDestinations(enabledDestinationCount.coerceAtLeast(1))
            val prepared = prepareStream(resultCode, data, videoSettings, audioSettings)
            if (!prepared) {
                LocalRecordingStorage.finalizeRecordingHandle(applicationContext, handle)
                finishSession()
                return "Failed to prepare capture source"
            }
        }

        activeRecordingHandle = handle
        recordController.setPendingFileDescriptor(handle.fileDescriptor)
        val listener = object : RecordController.Listener {
            override fun onStatusChange(status: RecordController.Status) {
                if (status == RecordController.Status.RECORDING) {
                    markHandleMuxedIfCurrent(handle)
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
            activeRecordingHandle = null
            LocalRecordingStorage.finalizeRecordingHandle(applicationContext, handle)
            if (!isStreaming()) finishSession()
            error.message ?: "Failed to start local recording"
        }
    }

    @Synchronized
    fun stopLocalRecording(
        reason: String? = null,
        isError: Boolean = false,
    ): Boolean {
        projectionCallbackHandler.removeCallbacks(storageCheckRunnable)
        val hadHandle = activeRecordingHandle != null || isRecording()
        val recCb = recordingCallback
        val result = stopRecordAndFinalize()
        if (RecordingPolicy.shouldFinishSession(isStreaming(), isRecording())) {
            finishSession()
        } else {
            updateNotification(activeNotificationText())
        }
        if (hadHandle) {
            deliverTerminalRecordingCallback(
                callback = recCb,
                result = result,
                reason = reason,
                isError = isError,
            )
        }
        return result is FinalizeResult.Saved
    }

    @Synchronized
    fun retryPendingPublication(): Boolean {
        val pending = pendingPublicationHandle ?: return true
        val result = LocalRecordingStorage.publishRecordingHandle(applicationContext, pending)
        if (result is FinalizeResult.Saved) {
            pendingPublicationHandle = null
            return true
        }
        return false
    }

    @Synchronized
    private fun markHandleMuxedIfCurrent(handle: LocalRecordingHandle) {
        if (activeRecordingHandle === handle) {
            handle.hasMuxedFrames = true
        }
    }

    @Synchronized
    private fun handleRecorderStarted(handle: LocalRecordingHandle) {
        if (activeRecordingHandle !== handle) return
        val notice = if (handle.storageCheckUnmeasured) {
            LocalRecordingStorage.UNMEASURED_STORAGE_NOTICE
        } else {
            null
        }
        recordingCallback?.onRecordingStarted(notice)
        updateActiveNotification()
    }

    @Synchronized
    private fun handleRecorderError(handle: LocalRecordingHandle, message: String) {
        if (activeRecordingHandle !== handle) return
        stopLocalRecording(reason = message, isError = true)
    }

    @Synchronized
    private fun checkActiveRecordingStorage() {
        val handle = activeRecordingHandle ?: return
        if (!isRecording()) return
        val storageCheck = LocalRecordingStorage.checkActiveRecordingStorage(applicationContext, handle)
        if (!RecordingPolicy.hasSufficientSpaceWhileRecording(storageCheck)) {
            stopLocalRecording(
                reason = "Low storage — partial recording saved",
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

    private fun stopRecordAndFinalize(): FinalizeResult {
        if (::multiStream.isInitialized && multiStream.isRecording) {
            runCatching { multiStream.stopRecord() }
                .onFailure { Log.e(TAG, "Failed to stop recorder cleanly", it) }
        }
        val handle = activeRecordingHandle ?: return FinalizeResult.Discarded
        val result = LocalRecordingStorage.finalizeRecordingHandle(applicationContext, handle)
        when (result) {
            is FinalizeResult.Saved, FinalizeResult.Discarded -> {
                activeRecordingHandle = null
                pendingPublicationHandle = null
            }
            is FinalizeResult.PublicationFailed -> {
                activeRecordingHandle = null
                pendingPublicationHandle = result.handle
            }
        }
        return result
    }

    private fun deliverTerminalRecordingCallback(
        callback: LocalRecordingListener?,
        result: FinalizeResult,
        reason: String?,
        isError: Boolean,
    ) {
        callback ?: return
        when (result) {
            is FinalizeResult.Saved -> {
                if (isError) {
                    callback.onRecordingError(reason ?: "Local recording failed", true)
                } else {
                    callback.onRecordingStopped(true, reason)
                }
            }
            is FinalizeResult.Discarded -> {
                if (isError) {
                    callback.onRecordingError(reason ?: "Local recording failed", false)
                } else {
                    callback.onRecordingStopped(false, reason)
                }
            }
            is FinalizeResult.PublicationFailed -> {
                val failureMessage = if (reason != null) "$reason (${result.reason})" else result.reason
                callback.onRecordingError(failureMessage, false)
            }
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
        stopRecordAndFinalize()
        stopStream()
        if (multiStream.isOnPreview) runCatching { multiStream.stopPreview() }
        multiStream.release()
        closeScreenSource()
        clearMediaProjection()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        previewSurface = null
        preparedPreview = null
        sessionPrepared = false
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
        if (isRecording()) {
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
    fun isSessionActive(): Boolean = isStreaming() || isRecording()

    /** Releases preparation resources when startup fails before RTMP begins. */
    @Synchronized
    fun abortPreparation() {
        if (isRecording()) {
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
            NoAudioSource(),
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
