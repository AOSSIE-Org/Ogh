package org.aossie.ogh.desktop.media.windows

import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.PlatformCapabilities
import com.ogh.shared.domain.StreamState
import com.ogh.shared.domain.StreamingStats
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import com.ogh.shared.media.MediaBackendListener
import com.ogh.shared.media.MediaPermissionState
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.aossie.ogh.desktop.media.DesktopPauseSlate
import org.aossie.ogh.desktop.media.DesktopPreviewFrame
import org.aossie.ogh.desktop.media.DesktopPreviewMediaBackend
import org.aossie.ogh.desktop.media.FfmpegExecutable
import org.aossie.ogh.desktop.media.FfmpegSingleEncodeSession

/**
 * Windows [DesktopPreviewMediaBackend] owning native screen (`gdigrab`), camera (`dshow`),
 * audio input / detected loopback capture, live preview frames, pause slate, and single-encode
 * multi-destination RTMP/RTMPS publishing via FFmpeg.
 */
class WindowsMediaBackend(
    private val osName: String = System.getProperty("os.name").orEmpty(),
    private val ffmpegPath: String? = FfmpegExecutable.locate(osName = osName)?.toString(),
    deviceEnumerator: (String) -> WindowsMediaDevices = WindowsDeviceCatalog::enumerate,
) : DesktopPreviewMediaBackend, FfmpegSingleEncodeSession.MediaSessionCallback {

    private val isWindows = osName.lowercase().contains("win")
    private val stateMutex = Mutex()
    private val frameSequence = AtomicLong(0L)

    private var devices: WindowsMediaDevices = if (isWindows && ffmpegPath != null) {
        deviceEnumerator(ffmpegPath)
    } else {
        WindowsMediaDevices(emptyList(), emptyList(), emptyList())
    }

    private val _capabilities = MutableStateFlow(computeCapabilities())
    override val capabilities: StateFlow<PlatformCapabilities> = _capabilities.asStateFlow()

    private val _previewFrame = MutableStateFlow<DesktopPreviewFrame?>(null)
    override val previewFrame: StateFlow<DesktopPreviewFrame?> = _previewFrame.asStateFlow()

    private var listener: MediaBackendListener? = null
    private var currentVideoSettings = VideoSettings()
    private var videoSource: WindowsFfmpegVideoSource? = null
    private var audioSource: WindowsAudioCaptureSource? = null
    private var encodeSession: FfmpegSingleEncodeSession? = null
    private var pauseSlateFrame: ByteArray? = null

    @Volatile
    private var videoHidden = false

    private fun computeCapabilities(): PlatformCapabilities {
        if (!isWindows) {
            return PlatformCapabilities.desktopFoundation().copy(
                unavailableStreamingReason = "Windows capture backend is inactive on $osName.",
            )
        }
        if (ffmpegPath == null) {
            return PlatformCapabilities.desktopFoundation().copy(
                unavailableStreamingReason =
                    "FFmpeg binary not found. Place ffmpeg.exe on PATH, in OGH_FFMPEG_PATH, or in bundled app resources.",
            )
        }
        return PlatformCapabilities(
            screenCaptureAvailable = true,
            availableVideoSources = devices.videoSources(),
            microphoneAvailable = devices.microphones.isNotEmpty(),
            systemAudioAvailable = devices.loopbackAudioDevices.isNotEmpty(),
            supportsLiveStreaming = true,
            supportsOrientationLock = false,
            supportsKeepScreenAwake = false,
            supportsPauseImagePicker = true,
            supportsSecureCredentialPersistence = false,
            supportedProviders = emptySet(),
            unavailableStreamingReason = null,
        )
    }

    override fun setListener(listener: MediaBackendListener?) {
        this.listener = listener
    }

    override suspend fun checkCapturePermissions(
        videoSource: VideoSource,
        audioSettings: AudioSettings,
    ): MediaPermissionState {
        val caps = _capabilities.value
        if (!caps.supportsLiveStreaming || ffmpegPath == null) {
            return MediaPermissionState.Unsupported(
                caps.unavailableStreamingReason ?: PlatformCapabilities.DESKTOP_CAPTURE_UNAVAILABLE,
            )
        }
        if (videoSource.usesCamera && devices.cameraDeviceFor(videoSource) == null) {
            return MediaPermissionState.Denied("Selected Windows camera device is unavailable.")
        }
        if (audioSettings.enableMicrophone && !caps.microphoneAvailable) {
            return MediaPermissionState.Denied("No Windows microphone input device was detected.")
        }
        if (audioSettings.enableSystemAudio && !caps.systemAudioAvailable) {
            return MediaPermissionState.Unsupported(
                "System audio capture requires an active Windows loopback/Stereo Mix input device.",
            )
        }
        return MediaPermissionState.Granted
    }

    override fun updatePreviewConfig(videoSettings: VideoSettings) {
        currentVideoSettings = videoSettings
        val caps = _capabilities.value
        if (!caps.supportsLiveStreaming || ffmpegPath == null) return
        if (encodeSession != null) return
        restartVideoGrabber(videoSettings)
    }

    override fun stopPreview() {
        if (encodeSession == null) {
            videoSource?.stop()
            videoSource = null
            _previewFrame.value = null
        }
    }

    override suspend fun startSession(
        endpoints: List<String>,
        videoSettings: VideoSettings,
        audioSettings: AudioSettings,
    ): Result<Unit> = stateMutex.withLock {
        val binary = ffmpegPath ?: return@withLock Result.failure(
            UnsupportedOperationException(
                _capabilities.value.unavailableStreamingReason
                    ?: PlatformCapabilities.DESKTOP_CAPTURE_UNAVAILABLE,
            ),
        )
        if (endpoints.isEmpty()) {
            return@withLock Result.failure(IllegalArgumentException("No endpoints enabled"))
        }

        withContext(Dispatchers.IO) {
            stopSessionLocked()
            currentVideoSettings = videoSettings
            videoHidden = false

            val width = videoSettings.resolution.width
            val height = videoSettings.resolution.height
            pauseSlateFrame = DesktopPauseSlate.createBgraFrame(
                width = width,
                height = height,
                customImagePath = videoSettings.pauseImageUri,
            )

            restartVideoGrabber(videoSettings).onFailure { error ->
                stopSessionLocked()
                return@withContext Result.failure(error)
            }

            val audio = WindowsAudioCaptureSource(
                initialSettings = audioSettings,
                ffmpegBinary = binary,
                microphoneDevice = devices.microphones.firstOrNull(),
                loopbackDevice = devices.loopbackAudioDevices.firstOrNull(),
            ).also { it.start() }
            audioSource = audio

            val session = FfmpegSingleEncodeSession(
                ffmpegBinary = binary,
                videoSettings = videoSettings,
                audioSettings = audioSettings,
                endpoints = endpoints,
                frameProvider = ::provideEncoderFrame,
                audioSource = audio,
                listener = this@WindowsMediaBackend,
                useTeeMuxer = endpoints.size > 1,
            )
            val started = session.start()
            if (started.isFailure) {
                stopSessionLocked()
                return@withContext started
            }
            encodeSession = session
            Result.success(Unit)
        }
    }

    override suspend fun stopSession() {
        stateMutex.withLock {
            withContext(Dispatchers.IO) {
                stopSessionLocked()
            }
        }
    }

    override suspend fun setVideoHidden(hidden: Boolean): Boolean = stateMutex.withLock {
        if (encodeSession == null) return@withLock false
        videoHidden = hidden
        true
    }

    override suspend fun switchVideoSource(source: VideoSource): Boolean = stateMutex.withLock {
        if (encodeSession == null) return@withLock false
        if (source.usesCamera && devices.cameraDeviceFor(source) == null) return@withLock false
        currentVideoSettings = currentVideoSettings.copy(source = source)
        withContext(Dispatchers.IO) {
            restartVideoGrabber(currentVideoSettings).isSuccess
        }
    }

    override suspend fun updateLiveAudio(audioSettings: AudioSettings): Boolean = stateMutex.withLock {
        val activeAudio = audioSource ?: return@withLock false
        val perm = checkCapturePermissions(currentVideoSettings.source, audioSettings)
        if (perm !is MediaPermissionState.Granted) return@withLock false
        activeAudio.updateAudioSettings(audioSettings)
        true
    }

    override fun close() {
        stopSessionLocked()
        videoSource?.stop()
        videoSource = null
        _previewFrame.value = null
    }

    override fun onSessionState(state: StreamState, message: String) {
        if (!state.locksConfiguration) {
            encodeSession = null
            audioSource?.stop()
            audioSource = null
            videoHidden = false
        }
        listener?.onStateChanged(state, message)
    }

    override fun onSessionStats(stats: StreamingStats) {
        listener?.onStatsUpdated(stats)
    }

    private fun provideEncoderFrame(): ByteArray {
        val slate = pauseSlateFrame ?: DesktopPauseSlate.createBgraFrame(
            width = currentVideoSettings.resolution.width,
            height = currentVideoSettings.resolution.height,
            customImagePath = currentVideoSettings.pauseImageUri,
        ).also { pauseSlateFrame = it }

        if (videoHidden) return slate
        return videoSource?.latestFrameBgra() ?: slate
    }

    private fun restartVideoGrabber(videoSettings: VideoSettings): Result<Unit> {
        val binary = ffmpegPath ?: return Result.failure(UnsupportedOperationException("FFmpeg unavailable"))
        videoSource?.stop()
        val width = videoSettings.resolution.width
        val height = videoSettings.resolution.height
        val inputArgs = when (videoSettings.source) {
            VideoSource.SCREEN -> WindowsFfmpegVideoSource.screenArgs(videoSettings.fps)
            VideoSource.BACK_CAMERA, VideoSource.FRONT_CAMERA -> {
                val camera = devices.cameraDeviceFor(videoSettings.source)
                    ?: return Result.failure(IllegalStateException("Camera unavailable"))
                WindowsFfmpegVideoSource.cameraArgs(camera, videoSettings.fps)
            }
        }
        val grabber = WindowsFfmpegVideoSource(
            width = width,
            height = height,
            fps = videoSettings.fps,
            ffmpegBinary = binary,
            inputArgs = inputArgs,
            onFrame = { bytes ->
                _previewFrame.value = DesktopPreviewFrame(
                    width = width,
                    height = height,
                    bgraBytes = bytes,
                    sequence = frameSequence.incrementAndGet(),
                )
            },
            onFailure = { reason ->
                if (encodeSession != null) {
                    listener?.onStateChanged(StreamState.ERROR, "Capture failed: $reason")
                }
            },
        )
        videoSource = grabber
        return grabber.start()
    }

    private fun stopSessionLocked() {
        encodeSession?.stop(userRequested = true)
        encodeSession = null
        audioSource?.stop()
        audioSource = null
        videoHidden = false
    }
}

