package org.aossie.ogh.desktop.media

import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.StreamState
import com.ogh.shared.domain.StreamingStats
import com.ogh.shared.domain.VideoSettings
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.concurrent.thread

/** Supplies packed BGRA frames matching [width] x [height] for preview and encoding. */
interface DesktopVideoFrameSource {
    val width: Int
    val height: Int
    fun latestFrameBgra(): ByteArray?
    fun stop()
}

/** Supplies interleaved 16-bit signed little-endian PCM chunks for the active session. */
interface DesktopAudioPcmSource {
    fun readPcmChunk(byteCount: Int): ByteArray
    fun updateAudioSettings(audioSettings: AudioSettings)
    fun stop()
}

/**
 * Runs one FFmpeg H.264/AAC encoding process that fans out via `-f tee` to all
 * enabled endpoints simultaneously while tolerating transient per-output failures.
 */
class FfmpegSingleEncodeSession(
    private val ffmpegBinary: String,
    private val videoSettings: VideoSettings,
    private val audioSettings: AudioSettings,
    private val endpoints: List<String>,
    private val frameProvider: () -> ByteArray,
    private val audioSource: DesktopAudioPcmSource,
    private val listener: MediaSessionCallback,
    private val useTeeMuxer: Boolean = true,
) {
    interface MediaSessionCallback {
        fun onSessionState(state: StreamState, message: String)
        fun onSessionStats(stats: StreamingStats)
    }

    private val running = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var process: Process? = null
    private val workerThreads = mutableListOf<Thread>()

    fun start(): Result<Unit> = runCatching {
        check(running.compareAndSet(false, true)) { "Session is already active" }

        val socket = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        serverSocket = socket
        val command = FfmpegCommandBuilder.buildSingleEncodeTeeCommand(
            ffmpegBinary = ffmpegBinary,
            videoSettings = videoSettings,
            audioSettings = audioSettings,
            audioPort = socket.localPort,
            endpoints = endpoints,
            useTeeMuxer = useTeeMuxer,
        )

        val proc = ProcessBuilder(command).start()
        process = proc
        val startTimeMs = System.currentTimeMillis()
        val liveNotified = AtomicBoolean(false)

        val audioThread = thread(
            isDaemon = true,
            name = "ogh-ffmpeg-audio",
        ) {
            runAudioFeed(socket, audioSettings)
        }

        val stderrThread = thread(
            isDaemon = true,
            name = "ogh-ffmpeg-stderr",
        ) {
            runStderrMonitor(proc, startTimeMs, liveNotified)
        }

        val videoThread = thread(
            isDaemon = true,
            name = "ogh-ffmpeg-video",
        ) {
            runVideoFeed(proc, liveNotified)
        }

        workerThreads += listOf(audioThread, stderrThread, videoThread)
    }.onFailure { error ->
        stop(userRequested = false)
        LOGGER.log(Level.WARNING, "Failed to start FFmpeg session: ${error.message}")
    }

    private fun runVideoFeed(proc: Process, liveNotified: AtomicBoolean) {
        val fps = videoSettings.fps.coerceAtLeast(1)
        val frameIntervalNs = 1_000_000_000L / fps
        val expectedBytes = videoSettings.resolution.width * videoSettings.resolution.height * 4
        var nextFrameDeadline = System.nanoTime()

        try {
            proc.outputStream.use { stdin ->
                while (running.get() && proc.isAlive) {
                    val frame = frameProvider()
                    if (frame.size == expectedBytes) {
                        stdin.write(frame)
                        stdin.flush()
                        if (liveNotified.compareAndSet(false, true)) {
                            listener.onSessionState(StreamState.STREAMING, "Live")
                        }
                    }
                    nextFrameDeadline += frameIntervalNs
                    val remainingNs = nextFrameDeadline - System.nanoTime()
                    if (remainingNs > 0) {
                        val ms = remainingNs / 1_000_000L
                        val ns = (remainingNs % 1_000_000L).toInt()
                        Thread.sleep(ms, ns)
                    } else if (remainingNs < -frameIntervalNs * 4) {
                        nextFrameDeadline = System.nanoTime()
                    }
                }
            }
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: Exception) {
            if (!stopRequested.get() && running.get()) {
                LOGGER.log(Level.FINE, "Video pipe closed: ${error.message}")
            }
        }
    }

    private fun runAudioFeed(socket: ServerSocket, settings: AudioSettings) {
        val channels = if (settings.stereo) 2 else 1
        val chunkFrames = (settings.sampleRate / 50).coerceAtLeast(256)
        val chunkBytes = chunkFrames * channels * 2
        val intervalNs = (1_000_000_000L * chunkFrames) / settings.sampleRate

        try {
            socket.soTimeout = 15_000
            socket.accept().use { client ->
                client.getOutputStream().use { audioOut ->
                    var nextDeadline = System.nanoTime()
                    while (running.get()) {
                        val pcm = audioSource.readPcmChunk(chunkBytes)
                        audioOut.write(pcm)
                        audioOut.flush()

                        nextDeadline += intervalNs
                        val remainingNs = nextDeadline - System.nanoTime()
                        if (remainingNs > 0) {
                            Thread.sleep(remainingNs / 1_000_000L, (remainingNs % 1_000_000L).toInt())
                        } else if (remainingNs < -intervalNs * 4) {
                            nextDeadline = System.nanoTime()
                        }
                    }
                }
            }
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: Exception) {
            if (!stopRequested.get() && running.get()) {
                LOGGER.log(Level.FINE, "Audio socket closed: ${error.message}")
            }
        }
    }

    private fun runStderrMonitor(
        proc: Process,
        startTimeMs: Long,
        liveNotified: AtomicBoolean,
    ) {
        var lastFailureMessage: String? = null
        try {
            BufferedReader(InputStreamReader(proc.errorStream, StandardCharsets.UTF_8)).use { reader ->
                while (running.get()) {
                    val raw = reader.readLine() ?: break
                    val redacted = FfmpegLogRedactor.redact(raw, endpoints)
                    val bitrate = FfmpegTelemetryParser.parseBitrateBps(redacted)
                    if (bitrate != null) {
                        if (liveNotified.compareAndSet(false, true)) {
                            listener.onSessionState(StreamState.STREAMING, "Live")
                        }
                        val elapsed = ((System.currentTimeMillis() - startTimeMs) / 1000L)
                            .coerceAtLeast(0L)
                        listener.onSessionStats(
                            StreamingStats(
                                currentBitrate = bitrate,
                                elapsedSeconds = elapsed,
                            ),
                        )
                    } else {
                        FfmpegTelemetryParser.classifyFailure(redacted)?.let { classified ->
                            lastFailureMessage = classified
                        }
                        LOGGER.log(Level.WARNING, "[FFmpeg] $redacted")
                    }
                }
            }
            val exitCode = proc.waitFor()
            if (!stopRequested.get() && running.compareAndSet(true, false)) {
                val message = lastFailureMessage
                    ?: if (exitCode == 0) "Stream ended" else "Encoder stopped unexpectedly (exit $exitCode)"
                listener.onSessionState(
                    if (exitCode == 0) StreamState.STOPPED else StreamState.ERROR,
                    message,
                )
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: Exception) {
            if (!stopRequested.get() && running.compareAndSet(true, false)) {
                listener.onSessionState(
                    StreamState.ERROR,
                    lastFailureMessage ?: "Encoder stream interrupted",
                )
            }
        }
    }

    fun stop(userRequested: Boolean = true) {
        stopRequested.set(userRequested)
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null

        val proc = process
        process = null
        if (proc != null) {
            runCatching { proc.outputStream.close() }
            if (!proc.waitFor(2, TimeUnit.SECONDS)) {
                proc.destroy()
                if (!proc.waitFor(2, TimeUnit.SECONDS)) {
                    proc.destroyForcibly()
                }
            }
        }

        workerThreads.forEach { it.interrupt() }
        workerThreads.clear()
    }

    fun awaitCompletion(timeoutMs: Long): Boolean {
        val proc = process ?: return true
        return proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
    }

    private companion object {
        val LOGGER: Logger = Logger.getLogger(FfmpegSingleEncodeSession::class.java.name)
    }
}

