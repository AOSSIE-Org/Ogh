package org.aossie.ogh.desktop.media

import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.Resolution
import com.ogh.shared.domain.StreamState
import com.ogh.shared.domain.StreamingStats
import com.ogh.shared.domain.VideoSettings
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.aossie.ogh.desktop.media.windows.WindowsAudioCaptureSource
import org.junit.Assume.assumeTrue

class DesktopFfmpegPipelineTest {

    @Test
    fun singleEncodeTee_producesValidH264AndAacAcrossMultipleOutputs() {
        val ffmpeg = FfmpegExecutable.locate()?.toString()
        val ffprobe = FfmpegExecutable.locateFfprobe()?.toString()
        assumeTrue("FFmpeg/ffprobe required for pipeline integration test", ffmpeg != null && ffprobe != null)

        val tempDir = Files.createTempDirectory("ogh-ffmpeg-tee-test")
        try {
            val out1 = tempDir.resolve("out1.flv")
            val out2 = tempDir.resolve("out2.flv")
            val frame = DesktopPauseSlate.createBgraFrame(Resolution.LOW_360.width, Resolution.LOW_360.height)
            val liveSignal = CountDownLatch(1)
            val states = mutableListOf<StreamState>()

            val audioSource = object : DesktopAudioPcmSource {
                override fun readPcmChunk(byteCount: Int): ByteArray =
                    WindowsAudioCaptureSource.mixS16Le(ByteArray(byteCount), ByteArray(byteCount))
                override fun updateAudioSettings(audioSettings: AudioSettings) = Unit
                override fun stop() = Unit
            }

            val session = FfmpegSingleEncodeSession(
                ffmpegBinary = ffmpeg!!,
                videoSettings = VideoSettings(
                    resolution = Resolution.LOW_360,
                    fps = 15,
                    bitrate = 800_000,
                ),
                audioSettings = AudioSettings(
                    enableMicrophone = false,
                    enableSystemAudio = false,
                    sampleRate = 44_100,
                    stereo = false,
                    bitrate = 128_000,
                ),
                endpoints = listOf(out1.toAbsolutePath().toString(), out2.toAbsolutePath().toString()),
                frameProvider = { frame },
                audioSource = audioSource,
                listener = object : FfmpegSingleEncodeSession.MediaSessionCallback {
                    override fun onSessionState(state: StreamState, message: String) {
                        states += state
                        if (state == StreamState.STREAMING) liveSignal.countDown()
                    }

                    override fun onSessionStats(stats: StreamingStats) = Unit
                },
                useTeeMuxer = true,
            )

            assertTrue(session.start().isSuccess)
            assertTrue(liveSignal.await(10, TimeUnit.SECONDS))
            Thread.sleep(1200)
            session.stop(userRequested = true)

            assertTrue(Files.size(out1) > 1024L, "Expected playable FLV output 1")
            assertTrue(Files.size(out2) > 1024L, "Expected playable FLV output 2")

            listOf(out1, out2).forEach { output ->
                val probe = ProcessBuilder(
                    ffprobe!!,
                    "-v",
                    "error",
                    "-show_entries",
                    "stream=codec_name",
                    "-of",
                    "csv=p=0",
                    output.toAbsolutePath().toString(),
                ).redirectErrorStream(true).start()
                val codecs = probe.inputStream.bufferedReader().readText()
                assertEquals(0, probe.waitFor())
                assertTrue(codecs.contains("h264"), "Missing h264 stream in $output: $codecs")
                assertTrue(codecs.contains("aac"), "Missing aac stream in $output: $codecs")
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}

