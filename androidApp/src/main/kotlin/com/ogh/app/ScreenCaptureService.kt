package org.aossie.ogh

import android.graphics.Bitmap
import java.util.concurrent.Executors
import android.graphics.Color
import androidx.core.graphics.createBitmap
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
import android.os.SystemClock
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
import com.pedro.encoder.utils.gl.AspectRatioMode
import com.pedro.library.multiple.MultiStream
import com.pedro.library.multiple.MultiType
import com.ogh.shared.domain.AudioConfig
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.SceneOverlay
import com.ogh.shared.domain.SceneTransition
import com.ogh.shared.domain.DestinationConnectionStatus
import com.ogh.shared.domain.VideoConfig
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource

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

        /**
         * Longest wait for a rendered frame to show the slate or switch cover. GL
         * renders at least 15 frames per second while a session runs, so a longer
         * wait means the overlay filter is not drawing.
         */
        private const val COVER_APPLY_TIMEOUT_MS = 1_000L

        /**
         * How long the latched frame must stay unchanged after the old source
         * stops before the new one starts: several frame intervals, so a frame
         * still in flight from a released screen arrives under the cover.
         */
        private const val OLD_SOURCE_QUIET_MS = 150L
        private const val OLD_SOURCE_POLL_MS = 10L

        /** Long edge of transition frames, which are composed every frame. */
        private const val TRANSITION_LONG_EDGE = 960

        /** Longest wait for one transition frame to be drawn before composing the next. */
        private const val TRANSITION_FRAME_WAIT_MS = 120L

        /** How long a fade-in waits for the new source's first frame before showing the layers without fading. */
        private const val NEW_SOURCE_FRAME_WAIT_MS = 3_000L

        /** Opaque black shown while the base source changes. */
        private val SWITCH_COVER: Bitmap by lazy {
            createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        }
        private const val CHANNEL_ID = "ogh_streaming_channel"
        private const val NOTIFICATION_ID = 10001
        private const val EXTRA_USES_MEDIA_PROJECTION = "uses_media_projection"
        private const val EXTRA_USES_CAMERA = "uses_camera"
        private const val EXTRA_USES_MICROPHONE = "uses_microphone"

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

    /** External callback to forward connection events to the UI layer. */
    @Volatile
    var connectionCallback: ConnectChecker? = null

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
     * Draws the active scene's layers, or the pause slate, as the pipeline's only
     * filter. One instance serves every pipeline this service creates.
     */
    private val overlayFilter by lazy { SceneOverlayFilter(latchedFrameTimestamp = ::latchedFrameTimestamp) }

    /** Composes layers for [overlayFilter]; holds decoded images only for the current composition. */
    private val overlayRenderer by lazy { SceneOverlayRenderer(applicationContext) }

    /** The layers of the scene the pipeline shows, including a scene being switched to. */
    private var sceneOverlays: List<SceneOverlay> = emptyList()

    /** The composition size last published, to recompose only when it changes. */
    private var publishedCanvas: Pair<Int, Int>? = null

    /** Rejects overlay updates older than one already applied. */
    private val overlayRevisions = LatestRevision()

    /**
     * True while the switch cover is held (a source change or a reshaping
     * rotation), so layout changes wait until the new picture is ready.
     */
    private var coverHeld = false

    /**
     * Applies physical orientation changes off the main thread: a change that
     * reshapes the camera picture waits for covered frames to be drawn.
     */
    private val orientationExecutor = Executors.newSingleThreadExecutor { Thread(it, "OghOrientation") }

    /**
     * Receives the IDs of visible layers whose content could not be loaded each
     * time layers are composed, including before a session. Called under the
     * service lock; it must not call back into the service.
     */
    @Volatile
    var overlayAvailabilityListener: ((Set<String>) -> Unit)? = null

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
        ) { orientation -> orientationExecutor.execute { onPhysicalOrientationChanged(orientation) } }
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
        if (!isStreaming()) clearPreview()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.i(TAG, "Service destroyed — releasing resources")
        instance = null
        if (::physicalOrientationTracker.isInitialized) physicalOrientationTracker.stop()
        orientationExecutor.shutdownNow()
        releasePipeline()
    }

    private fun releasePipeline() {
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
        statusRouter.clear()
        outputs.retire()
        overlayRenderer.clear()
    }

    // --- Public API for ViewModel/Activity ---

    /** Rebuilds the publisher for the exact number of enabled RTMP destinations. */
    @Synchronized
    fun configureDestinations(count: Int) {
        require(count > 0) { "At least one destination is required" }
        // A pipeline whose outputs have all ended belongs to the session that just
        // failed; its release is tied to that pipeline, so a new session gets a new one.
        if (outputs.canReuseCurrent(count)) return

        clearPreview()
        stopStream()
        multiStream.release()
        destinationCount = count
        initializeStream(count)
        preparedPreview = null
        sessionPrepared = false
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

        if (multiStream.isStreaming) {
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
            startingGl { multiStream.startPreview(surface, width, height) }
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

        val callback = connectionCallback

        finishSession()

        callback?.onConnectionFailed(
            "Screen capture permission ended",
        )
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
        if (!multiStream.isStreaming || videoPaused) return false
        return runCatching {
            videoPaused = true
            val generation = publishOverlays()
            // Video counts as hidden only once a rendered frame shows the slate.
            check(overlayFilter.content.awaitApplied(generation, COVER_APPLY_TIMEOUT_MS)) {
                "No rendered frame showed the pause image"
            }
            multiStream.requestKeyframe()
            updateNotification("Video hidden — stream remains live")
            true
        }.getOrElse { error ->
            Log.e(TAG, "Failed to display pause image", error)
            videoPaused = false
            runCatching { publishOverlays() }
            false
        }
    }

    /** Restores the selected screen or camera source without reconnecting RTMP. */
    @Synchronized
    fun resumeVideo(): Boolean {
        if (!multiStream.isStreaming || !videoPaused) return false
        return runCatching {
            videoPaused = false
            publishOverlays()
            applyCameraOrientation()
            multiStream.requestKeyframe()
            updateNotification("Streaming in progress…")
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
            startingGl {
                endpoints.forEachIndexed { index, endpoint ->
                    Log.i(TAG, "Starting RTMP destination ${index + 1}/$destinationCount (key redacted)")
                    multiStream.startStream(MultiType.RTMP, index, endpoint)
                    startedIndices.add(index)
                }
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
        // A preview that outlives the stream must show the layers again, not the slate.
        if (videoPaused) {
            videoPaused = false
            runCatching { publishOverlays() }
        }
    }

    // --- Scene layers ---

    /**
     * Shows [overlays] as the pipeline's layers from the next rendered frame.
     * Composes them even while GL is stopped, so unreadable images are reported
     * before a session starts.
     */
    @Synchronized
    fun setSceneOverlays(overlays: List<SceneOverlay>, revision: Long, transition: SceneTransition? = null) {
        // An update queued before a later one (for example the layers set when a
        // session starts or a source switch begins) must not replace it.
        if (!overlayRevisions.accept(revision)) return
        sceneOverlays = overlays
        val plan = planTransition(transition, changesSource = false, isStreaming = isStreaming(), isVideoHidden = videoPaused)
        if (plan.crossfadeMs > 0 && isGlActive()) crossfadeTo(composeShown(), plan.crossfadeMs) else publishOverlays()
    }

    private fun isGlActive(): Boolean =
        ::multiStream.isInitialized && (multiStream.isOnPreview || multiStream.isStreaming)

    /**
     * Composes the slate or the current layers for the current canvas and hands
     * them to the GL thread; returns the submission's generation. With
     * [gateOnFrameAfter], layers wait for the first frame latched after that
     * timestamp, keeping the switch cover until then.
     */
    private fun publishOverlays(gateOnFrameAfter: Long? = null): Long {
        val shown = composeShown()
        val gate = gateOnFrameAfter.takeIf { isGlActive() && !videoPaused }
        return overlayFilter.content.submit(shown, gate)
    }

    /**
     * Composes what the overlay filter should show for the current canvas: the
     * slate while video is hidden, otherwise the scene's layers (reporting any
     * that cannot be loaded).
     */
    private fun composeShown(): Bitmap {
        val canvas = overlayCanvasSize()
        publishedCanvas = canvas
        val (width, height) = canvas
        if (videoPaused) {
            return PauseSlateFactory(applicationContext).create(pauseImageUri?.let(Uri::parse), width, height)
        }
        val composition = runCatching { overlayRenderer.compose(sceneOverlays, width, height) }
            .getOrElse { error ->
                Log.e(TAG, "Failed to compose scene layers", error)
                SceneOverlayRenderer.Composition(
                    SceneOverlayFilter.EMPTY,
                    sceneOverlays.filter(SceneOverlay::visible).map(SceneOverlay::id).toSet(),
                )
            }
        if (composition.unavailable.isNotEmpty()) {
            Log.w(TAG, "Some scene layers are unavailable: ${describeOverlays(composition.unavailable, sceneOverlays)}")
        }
        overlayAvailabilityListener?.invoke(composition.unavailable)
        return composition.bitmap
    }

    // --- Scene transitions ---

    /** Composition size for transition frames: smaller, as they are composed every frame. */
    private fun transitionCanvasSize(): Pair<Int, Int> = overlayCanvas(
        encodedWidth = videoConfig.width,
        encodedHeight = videoConfig.height,
        portraitCameraPicture = selectedVideoSource.usesCamera && physicalOrientationTracker.current.isPortrait,
        maxLongEdge = TRANSITION_LONG_EDGE,
    )

    /** Hands one transition frame to the GL thread and waits until a rendered frame shows it. */
    private fun showTransitionFrame(frame: Bitmap) {
        overlayFilter.content.awaitApplied(overlayFilter.content.submit(frame), TRANSITION_FRAME_WAIT_MS)
    }

    /** Shows the frames of one transition phase, paced by the clock (see [runTransitionPhase]). */
    private inline fun animatePhase(durationMs: Int, crossinline frameAt: (progress: Float) -> Bitmap) {
        runTransitionPhase(
            durationMs = durationMs,
            now = SystemClock::uptimeMillis,
            sleep = Thread::sleep,
        ) { progress -> showTransitionFrame(frameAt(progress)) }
    }

    /** Crossfades from the content shown now to [target] over [durationMs], ending on [target]. */
    private fun crossfadeTo(target: Bitmap, durationMs: Int) {
        val from = overlayFilter.content.current ?: SceneOverlayFilter.EMPTY
        val (width, height) = transitionCanvasSize()
        animatePhase(durationMs) { progress -> overlayRenderer.crossfadeFrame(from, target, progress, width, height) }
        overlayFilter.content.submit(target)
    }

    /** Fades the output (layers and video) to black over [durationMs]; the last frame is opaque. */
    private fun fadeToBlack(durationMs: Int) {
        val from = overlayFilter.content.current ?: SceneOverlayFilter.EMPTY
        val (width, height) = transitionCanvasSize()
        animatePhase(durationMs) { progress -> overlayRenderer.fadeFrame(from, progress, width, height) }
        showTransitionFrame(overlayRenderer.fadeFrame(from, 1f, width, height))
    }

    /**
     * Fades in the current layers from black over [durationMs] once the new
     * source delivers a frame after [gate]. The first, opaque frame stays gated
     * like a cut; if the new source delivers nothing in time, the final layers
     * replace it, still gated, so no older frame is ever shown.
     */
    private fun fadeInFromBlack(gate: Long, durationMs: Int) {
        val target = composeShown()
        val (width, height) = transitionCanvasSize()
        val first = overlayFilter.content.submit(overlayRenderer.fadeFrame(target, 1f, width, height), gate)
        if (!overlayFilter.content.awaitApplied(first, NEW_SOURCE_FRAME_WAIT_MS)) {
            overlayFilter.content.submit(target, gate)
            return
        }
        animatePhase(durationMs) { progress -> overlayRenderer.fadeFrame(target, 1f - progress, width, height) }
        overlayFilter.content.submit(target)
    }

    /** The base source's latest latched frame timestamp, or 0 before GL has a texture. */
    private fun latchedFrameTimestamp(): Long =
        runCatching { multiStream.getGlInterface().surfaceTexture.timestamp }.getOrDefault(0L)

    /**
     * Runs [start], which may start the pipeline's GL. A GL that starts fresh has
     * no filters (stopping GL releases them), so the overlay filter is set again.
     * `setFilter` is one queued operation that leaves exactly that filter, so it
     * applies on the first rendered frame, and replaying it after a later GL
     * restart (RootEncoder keeps its queue) still leaves exactly that filter.
     */
    private inline fun <T> startingGl(start: () -> T): T {
        val startsFresh = !isGlActive()
        val result = start()
        if (startsFresh && isGlActive()) multiStream.getGlInterface().setFilter(overlayFilter)
        return result
    }

    /**
     * Replaces the base source behind an opaque cover and returns the latched
     * frame timestamp to gate the new layers on, or null when nothing needs
     * covering (GL stopped, or the slate already hides the video).
     *
     * The old source is first replaced by [NoVideoSource], which delivers no
     * frames, and one more frame is rendered so anything the old source still
     * queued is latched under the cover. A released screen can still deliver a
     * frame that was in flight, so the cover also stays until the latched
     * timestamp has stopped changing. The timestamp is read before the new
     * source starts, so the next different timestamp can only be a frame of
     * the new source, even its first one (a reattached screen delivers one at
     * once). The cover stays until that frame: there is no timeout that could
     * uncover an old frame.
     */
    private fun changeBaseSourceCovered(next: EncoderVideoSource): Long? {
        val covered = !videoPaused && isGlActive()
        if (covered) {
            coverUntilDrawn()
            multiStream.changeVideoSource(NoVideoSource())
            coverUntilDrawn()
        }
        val baseline = if (covered) settledFrameTimestamp() else null
        multiStream.changeVideoSource(next)
        return baseline
    }

    /** The latched frame timestamp once the stopped source has delivered its last frame. */
    private fun settledFrameTimestamp(): Long {
        val result = awaitSettled(
            read = ::latchedFrameTimestamp,
            quietMs = OLD_SOURCE_QUIET_MS,
            timeoutMs = COVER_APPLY_TIMEOUT_MS,
            pollMs = OLD_SOURCE_POLL_MS,
            now = SystemClock::uptimeMillis,
            sleep = Thread::sleep,
        )
        if (!result.settled) Log.w(TAG, "Previous video source still delivered frames when the switch continued")
        return result.value
    }

    /** Shows the opaque switch cover and waits until a rendered frame shows it. */
    private fun coverUntilDrawn() {
        val generation = overlayFilter.content.submit(SWITCH_COVER)
        if (!overlayFilter.content.awaitApplied(generation, COVER_APPLY_TIMEOUT_MS)) {
            Log.w(TAG, "Switch cover not drawn yet; no frame was rendered")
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
        if (!::multiStream.isInitialized || !multiStream.isStreaming) {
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

            updateNotification(
                if (videoPaused) {
                    "Video hidden — stream remains live"
                } else {
                    "Streaming in progress…"
                },
            )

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
     *
     * [overlays] are the layers of the scene being switched to. They appear on
     * the first frame the new source delivers, so the previous source's last
     * frame is never shown with them; a failed switch restores the previous
     * source and layers the same way.
     */
    @Synchronized
    fun switchVideoSource(
        source: VideoSource,
        resultCode: Int? = null,
        data: Intent? = null,
        overlays: List<SceneOverlay>,
        overlayRevision: Long,
        transition: SceneTransition? = null,
    ): Boolean {
        if (!multiStream.isStreaming) return false
        if (source == selectedVideoSource) return true

        val previousSource = selectedVideoSource
        val previousProjection = mediaProjection
        val previousOverlays = sceneOverlays
        var createdProjection: MediaProjection? = null
        coverHeld = true
        try {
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
                if (overlayRevisions.accept(overlayRevision)) sceneOverlays = overlays
                val plan = planTransition(transition, changesSource = true, isStreaming = true, isVideoHidden = videoPaused)
                if (plan.fadeOutMs > 0 && isGlActive()) fadeToBlack(plan.fadeOutMs)
                val gate = changeBaseSourceCovered(createVideoSource(source, mediaProjection))
                multiStream.requestKeyframe()
                applyCameraOrientation()
                multiStream.getGlInterface().setAspectRatioMode(
                    if (source.usesCamera) AspectRatioMode.Fill else AspectRatioMode.Adjust,
                )
                if (plan.fadeInMs > 0 && gate != null) fadeInFromBlack(gate, plan.fadeInMs) else publishOverlays(gate)
                startForegroundNotification(
                    usesMediaProjection = mediaProjection != null,
                    usesCamera = source.usesCamera,
                    usesMicrophone = micEnabled,
                )
                updateNotification(
                    if (videoPaused) "Video hidden — source selected" else "Streaming in progress…",
                )
                true
            }.getOrElse { error ->
                Log.e(TAG, "Failed to switch video source", error)
                selectedVideoSource = previousSource
                sceneOverlays = previousOverlays
                if (createdProjection != null && previousProjection == null) {
                    closeScreenSource()
                    clearMediaProjection()
                }
                val gate = runCatching {
                    changeBaseSourceCovered(createVideoSource(previousSource, previousProjection))
                        .also { multiStream.requestKeyframe() }
                }.onFailure { rollbackError ->
                    Log.e(TAG, "Failed to restore the previous video source", rollbackError)
                }.getOrNull()
                applyCameraOrientation()
                runCatching { publishOverlays(gateOnFrameAfter = gate) }
                startForegroundNotification(
                    usesMediaProjection = previousProjection != null,
                    usesCamera = previousSource.usesCamera,
                    usesMicrophone = micEnabled,
                )
                false
            }
        } finally {
            coverHeld = false
        }
    }

    /** Ends a session and releases projection/audio data while keeping a bound preview host usable. */
    @Synchronized
    fun finishSession() {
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
        if (outputs.isCurrent(pipeline)) finishSession()
    }

    /** Whether the stream is currently publishing. */
    @Synchronized
    fun isStreaming(): Boolean = multiStream.isStreaming

    /** Releases preparation resources when startup fails before RTMP begins. */
    @Synchronized
    fun abortPreparation() {
        finishSession()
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
            getGlInterface().setForceRender(true, 15)
        }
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

    /**
     * Applies a new physical orientation. When it changes the camera picture's
     * shape while the pipeline draws (portrait ↔ landscape), the stream viewport
     * would switch a frame or two before the recomposed layers arrive, so the
     * change cuts through the switch cover like a source change: the cover is
     * drawn, the new orientation applied, one more frame rendered under it, and
     * then the layers (or slate) for the new shape replace it.
     */
    @Synchronized
    private fun onPhysicalOrientationChanged(orientation: PhysicalOrientation) {
        if (!::multiStream.isInitialized || !selectedVideoSource.usesCamera) return
        if (!isGlActive() || overlayCanvasSize() == publishedCanvas) {
            applyCameraOrientation(orientation)
            return
        }
        coverUntilDrawn()
        coverHeld = true
        try {
            applyCameraOrientation(orientation)
        } finally {
            coverHeld = false
        }
        coverUntilDrawn()
        publishOverlays()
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
        relayoutOverlays()
    }

    /** Overlays follow the camera picture's shape, which follows physical orientation. */
    private fun overlayCanvasSize(): Pair<Int, Int> = overlayCanvas(
        encodedWidth = videoConfig.width,
        encodedHeight = videoConfig.height,
        portraitCameraPicture = selectedVideoSource.usesCamera &&
            physicalOrientationTracker.current.isPortrait,
    )

    /**
     * Recomposes the layers when the canvas they are laid out on changed shape.
     * A source switch publishes its own layers once the new source is ready.
     */
    private fun relayoutOverlays() {
        if (!coverHeld && overlayCanvasSize() != publishedCanvas) publishOverlays()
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
