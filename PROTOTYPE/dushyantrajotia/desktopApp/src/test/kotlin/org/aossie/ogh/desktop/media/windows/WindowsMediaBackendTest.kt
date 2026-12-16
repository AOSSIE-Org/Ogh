package org.aossie.ogh.desktop.media.windows

import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import com.ogh.shared.media.MediaPermissionState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.aossie.ogh.desktop.media.DesktopPauseSlate

class WindowsMediaBackendTest {

    @Test
    fun nonWindowsOrMissingFfmpeg_reportsExplicitUnsupportedCapabilities() = runTest {
        val nonWin = WindowsMediaBackend(osName = "Linux", ffmpegPath = "/usr/bin/ffmpeg")
        assertFalse(nonWin.capabilities.value.supportsLiveStreaming)
        assertIs<MediaPermissionState.Unsupported>(
            nonWin.checkCapturePermissions(VideoSource.SCREEN, AudioSettings()),
        )

        val missingFfmpeg = WindowsMediaBackend(osName = "Windows 11", ffmpegPath = null)
        assertFalse(missingFfmpeg.capabilities.value.supportsLiveStreaming)
        assertTrue(
            missingFfmpeg.capabilities.value.unavailableStreamingReason.orEmpty().contains("FFmpeg"),
        )
    }

    @Test
    fun windowsBackend_reflectsRealDevicesAndChecksPermissionsExplicitly() = runTest {
        val backend = WindowsMediaBackend(
            osName = "Windows 11",
            ffmpegPath = "C:\\ffmpeg\\ffmpeg.exe",
            deviceEnumerator = {
                WindowsMediaDevices(
                    cameras = listOf("Integrated Camera"),
                    microphones = listOf("Microphone Array"),
                    loopbackAudioDevices = emptyList(),
                )
            },
        )

        val caps = backend.capabilities.value
        assertTrue(caps.screenCaptureAvailable)
        assertTrue(caps.supportsLiveStreaming)
        assertTrue(caps.microphoneAvailable)
        assertFalse(caps.systemAudioAvailable)
        assertEquals(listOf(VideoSource.SCREEN, VideoSource.BACK_CAMERA), caps.availableVideoSources)

        assertIs<MediaPermissionState.Unsupported>(
            backend.checkCapturePermissions(
                VideoSource.SCREEN,
                AudioSettings(enableMicrophone = true, enableSystemAudio = true),
            ),
        )
        assertIs<MediaPermissionState.Denied>(
            backend.checkCapturePermissions(
                VideoSource.FRONT_CAMERA,
                AudioSettings(enableMicrophone = true, enableSystemAudio = false),
            ),
        )
        assertIs<MediaPermissionState.Granted>(
            backend.checkCapturePermissions(
                VideoSource.SCREEN,
                AudioSettings(enableMicrophone = true, enableSystemAudio = false),
            ),
        )
        assertTrue(
            backend.startSession(emptyList(), VideoSettings(), AudioSettings()).isFailure,
        )
    }

    @Test
    fun pauseSlate_rendersExactBgraBufferAndIgnoresMissingCustomFile() {
        val frame = DesktopPauseSlate.createBgraFrame(320, 180, customImagePath = "/does/not/exist.png")
        assertEquals(320 * 180 * 4, frame.size)
        assertTrue(frame.any { it != 0.toByte() })
    }
}

