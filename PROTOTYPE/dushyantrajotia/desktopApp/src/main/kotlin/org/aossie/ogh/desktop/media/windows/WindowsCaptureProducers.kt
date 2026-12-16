package org.aossie.ogh.desktop.media.windows

import com.ogh.shared.domain.AudioSettings
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Level
import java.util.logging.Logger
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.TargetDataLine
import kotlin.concurrent.thread
import org.aossie.ogh.desktop.media.DesktopAudioPcmSource
import org.aossie.ogh.desktop.media.DesktopVideoFrameSource

/**
 * Captures raw BGRA frames from Windows `gdigrab` (screen/window) or `dshow` (camera)
 * through a single FFmpeg capture process for both preview and encoding.
 */
class WindowsFfmpegVideoSource(
    override val width: Int,
    override val height: Int,
    private val fps: Int,
    private val ffmpegBinary: String,
    private val inputArgs: List<String>,
    private val onFrame: (ByteArray) -> Unit,
    private val onFailure: (String) -> Unit,
) : DesktopVideoFrameSource {

    private val running = AtomicBoolean(true)
    private val latestFrame = AtomicReference<ByteArray?>(null)
    private var process: Process? = null
    private var readerThread: Thread? = null

    fun start(): Result<Unit> = runCatching {
        val command = buildList {
            add(ffmpegBinary)
            add("-hide_banner")
            add("-loglevel")
            add("error")
            addAll(inputArgs)
            addAll(
                listOf(
                    "-vf",
                    "scale=${width}x$height:force_original_aspect_ratio=decrease," +
                        "pad=$width:$height:(ow-iw)/2:(oh-ih)/2:color=black,format=bgra",
                    "-r",
                    fps.coerceAtLeast(1).toString(),
                    "-f",
                    "rawvideo",
                    "-pix_fmt",
                    "bgra",
                    "pipe:1",
                ),
            )
        }

        val proc = ProcessBuilder(command).start()
        process = proc
        val frameSize = width * height * 4

        readerThread = thread(isDaemon = true, name = "ogh-win-video-grab") {
            val errLines = StringBuilder()
            val errThread = thread(isDaemon = true, name = "ogh-win-video-err") {
                runCatching {
                    proc.errorStream.bufferedReader().forEachLine { line ->
                        if (errLines.length < 1024) errLines.appendLine(line)
                    }
                }
            }
            try {
                BufferedInputStream(proc.inputStream, frameSize).use { input ->
                    val buffer = ByteArray(frameSize)
                    while (running.get() && proc.isAlive) {
                        readFully(input, buffer)
                        val copy = buffer.copyOf()
                        latestFrame.set(copy)
                        onFrame(copy)
                    }
                }
            } catch (_: EOFException) {
                // Capture stream closed.
            } catch (error: Exception) {
                if (running.get()) {
                    LOGGER.log(Level.WARNING, "Windows video capture error: ${error.message}")
                }
            } finally {
                runCatching { errThread.join(300) }
                if (running.getAndSet(false)) {
                    val reason = errLines.toString().trim().ifEmpty {
                        "Windows capture source disconnected"
                    }
                    onFailure(reason)
                }
            }
        }
    }

    override fun latestFrameBgra(): ByteArray? = latestFrame.get()

    override fun stop() {
        running.set(false)
        val proc = process
        process = null
        if (proc != null) {
            runCatching { proc.destroy() }
            if (!proc.waitFor(1, TimeUnit.SECONDS)) {
                runCatching { proc.destroyForcibly() }
            }
        }
        readerThread?.interrupt()
        readerThread = null
    }

    private fun readFully(input: InputStream, target: ByteArray) {
        var offset = 0
        while (offset < target.size) {
            val read = input.read(target, offset, target.size - offset)
            if (read < 0) throw EOFException("Unexpected end of capture stream")
            offset += read
        }
    }

    companion object {
        private val LOGGER: Logger = Logger.getLogger(WindowsFfmpegVideoSource::class.java.name)

        fun screenArgs(fps: Int, windowTitle: String? = null): List<String> = listOf(
            "-f",
            "gdigrab",
            "-framerate",
            fps.coerceAtLeast(1).toString(),
            "-draw_mouse",
            "1",
            "-i",
            windowTitle?.takeIf(String::isNotBlank)?.let { "title=$it" } ?: "desktop",
        )

        fun cameraArgs(deviceName: String, fps: Int): List<String> = listOf(
            "-f",
            "dshow",
            "-rtbufsize",
            "64M",
            "-framerate",
            fps.coerceAtLeast(1).toString(),
            "-i",
            "video=$deviceName",
        )
    }
}

/**
 * Captures Windows microphone and/or loopback PCM (`s16le`) without dropping the
 * continuous audio stream when muted or toggled live.
 */
class WindowsAudioCaptureSource(
    initialSettings: AudioSettings,
    private val ffmpegBinary: String,
    private val microphoneDevice: String?,
    private val loopbackDevice: String?,
) : DesktopAudioPcmSource {

    @Volatile
    private var settings: AudioSettings = initialSettings
    private val channels = if (initialSettings.stereo) 2 else 1
    private val sampleRate = initialSettings.sampleRate
    private val running = AtomicBoolean(true)

    private var micLine: TargetDataLine? = null
    private var micProcess: Process? = null
    private var loopbackProcess: Process? = null

    private val micRing = PcmRingBuffer(sampleRate * channels * 2)
    private val loopbackRing = PcmRingBuffer(sampleRate * channels * 2)

    fun start() {
        startMicrophoneCapture()
        startLoopbackCapture()
    }

    private fun startMicrophoneCapture() {
        val micName = microphoneDevice ?: return
        val format = AudioFormat(sampleRate.toFloat(), 16, channels, true, false)
        val openedLine = runCatching {
            val lineInfo = DataLine.Info(TargetDataLine::class.java, format)
            val target = AudioSystem.getLine(lineInfo) as TargetDataLine
            target.open(format)
            target.start()
            target
        }.getOrNull()

        if (openedLine != null) {
            micLine = openedLine
            thread(isDaemon = true, name = "ogh-win-mic-javasound") {
                val buf = ByteArray(2048)
                try {
                    while (running.get() && openedLine.isOpen) {
                        val read = openedLine.read(buf, 0, buf.size)
                        if (read > 0) micRing.write(buf, read)
                    }
                } catch (_: Exception) {
                    // Line closed on stop.
                }
            }
            return
        }

        micProcess = startDshowAudioProcess(micName, micRing, "ogh-win-mic-dshow")
    }

    private fun startLoopbackCapture() {
        val loopbackName = loopbackDevice ?: return
        loopbackProcess = startDshowAudioProcess(loopbackName, loopbackRing, "ogh-win-loopback-dshow")
    }

    private fun startDshowAudioProcess(
        deviceName: String,
        ring: PcmRingBuffer,
        threadName: String,
    ): Process? = runCatching {
        val proc = ProcessBuilder(
            ffmpegBinary,
            "-hide_banner",
            "-loglevel",
            "error",
            "-f",
            "dshow",
            "-i",
            "audio=$deviceName",
            "-ar",
            sampleRate.toString(),
            "-ac",
            channels.toString(),
            "-f",
            "s16le",
            "pipe:1",
        ).start()
        thread(isDaemon = true, name = threadName) {
            val buf = ByteArray(2048)
            try {
                proc.inputStream.use { stream ->
                    while (running.get() && proc.isAlive) {
                        val read = stream.read(buf)
                        if (read < 0) break
                        if (read > 0) ring.write(buf, read)
                    }
                }
            } catch (_: Exception) {
                // Process terminated on stop.
            }
        }
        proc
    }.onFailure {
        LOGGER.log(Level.WARNING, "Failed to open audio device $deviceName: ${it.message}")
    }.getOrNull()

    override fun readPcmChunk(byteCount: Int): ByteArray {
        val mic = if (settings.enableMicrophone) micRing.readOrNull(byteCount) else null
        val sys = if (settings.enableSystemAudio) loopbackRing.readOrNull(byteCount) else null
        return when {
            mic != null && sys != null -> mixS16Le(mic, sys)
            mic != null -> mic
            sys != null -> sys
            else -> ByteArray(byteCount)
        }
    }

    override fun updateAudioSettings(audioSettings: AudioSettings) {
        settings = audioSettings
    }

    override fun stop() {
        running.set(false)
        runCatching {
            micLine?.stop()
            micLine?.close()
        }
        micLine = null
        listOfNotNull(micProcess, loopbackProcess).forEach { proc ->
            runCatching { proc.destroy() }
            if (!proc.waitFor(1, TimeUnit.SECONDS)) {
                runCatching { proc.destroyForcibly() }
            }
        }
        micProcess = null
        loopbackProcess = null
    }

    private class PcmRingBuffer(capacity: Int) {
        private val buffer = ByteArray(capacity)
        private var readPos = 0
        private var writePos = 0
        private var available = 0

        @Synchronized
        fun write(data: ByteArray, length: Int) {
            for (i in 0 until length) {
                if (available == buffer.size) {
                    readPos = (readPos + 1) % buffer.size
                    available--
                }
                buffer[writePos] = data[i]
                writePos = (writePos + 1) % buffer.size
                available++
            }
        }

        @Synchronized
        fun readOrNull(length: Int): ByteArray? {
            if (available < length) return null
            val out = ByteArray(length)
            for (i in 0 until length) {
                out[i] = buffer[readPos]
                readPos = (readPos + 1) % buffer.size
                available--
            }
            return out
        }
    }

    companion object {
        private val LOGGER: Logger = Logger.getLogger(WindowsAudioCaptureSource::class.java.name)

        internal fun mixS16Le(first: ByteArray, second: ByteArray): ByteArray {
            val size = minOf(first.size, second.size) and 0x7FFFFFFE
            val out = ByteArray(size)
            val bufA = ByteBuffer.wrap(first).order(ByteOrder.LITTLE_ENDIAN)
            val bufB = ByteBuffer.wrap(second).order(ByteOrder.LITTLE_ENDIAN)
            val bufOut = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until size step 2) {
                val sum = bufA.getShort(i).toInt() + bufB.getShort(i).toInt()
                bufOut.putShort(i, sum.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
            }
            return out
        }
    }
}

