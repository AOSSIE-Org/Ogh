package org.aossie.ogh.desktop.media

import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.Resolution
import com.ogh.shared.domain.VideoSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FfmpegCommandBuilderTest {

    @Test
    fun singleEncodeTeeCommand_fansOutAllDestinationsFromOneEncode() {
        val cmd = FfmpegCommandBuilder.buildSingleEncodeTeeCommand(
            ffmpegBinary = "ffmpeg",
            videoSettings = VideoSettings(resolution = Resolution.FHD_1080, fps = 60, bitrate = 6_000_000),
            audioSettings = AudioSettings(sampleRate = 48_000, stereo = true, bitrate = 192_000),
            audioPort = 54321,
            endpoints = listOf("rtmp://a.example/live/k1", "rtmps://b.example/app/k2"),
            useTeeMuxer = true,
        )

        assertTrue(cmd.contains("libx264"))
        assertTrue(cmd.contains("aac"))
        assertTrue(cmd.contains("tcp://127.0.0.1:54321"))
        val teeArg = cmd.last()
        assertTrue(teeArg.contains("[f=flv:onfail=ignore]rtmp://a.example/live/k1"))
        assertTrue(teeArg.contains("[f=flv:onfail=ignore]rtmps://b.example/app/k2"))
    }

    @Test
    fun logRedactor_removesAllStreamKeysAndRtmpUrls() {
        val secretUrl = "rtmps://a.rtmp.youtube.com/live2/super-secret-stream-key-123"
        val rawLine = "Error writing to $secretUrl and fallback rtmp://twitch.tv/app/live_999_abc: Broken pipe"

        val redacted = FfmpegLogRedactor.redact(rawLine, listOf(secretUrl))
        assertFalse(redacted.contains("super-secret-stream-key-123"))
        assertFalse(redacted.contains("rtmp://twitch.tv"))
        assertFalse(redacted.contains("live_999_abc"))
        assertEquals("RTMP connection lost", FfmpegTelemetryParser.classifyFailure(redacted))
    }

    @Test
    fun telemetryParser_parsesBitrateKbpsToBps() {
        val line = "frame= 120 fps=30.0 q=28.0 size= 1024kB time=00:00:04.00 bitrate=2480.5kbits/s speed=1.0x"
        assertEquals(2_480_500L, FfmpegTelemetryParser.parseBitrateBps(line))
    }
}

