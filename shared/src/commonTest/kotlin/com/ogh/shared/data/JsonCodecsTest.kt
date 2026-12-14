package com.ogh.shared.data

import com.ogh.shared.domain.AppSettings
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.Destination
import com.ogh.shared.domain.LatencyMode
import com.ogh.shared.domain.PrivacyStatus
import com.ogh.shared.domain.Resolution
import com.ogh.shared.domain.StreamMetadata
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import kotlin.test.Test
import kotlin.test.assertEquals

class JsonCodecsTest {

    @Test
    fun settingsRoundTrip_preservesAllFields() {
        val settings = AppSettings(
            videoSettings = VideoSettings(
                source = VideoSource.FRONT_CAMERA,
                resolution = Resolution.FHD_1080,
                fps = 60,
                bitrate = 6_000_000,
                lockOrientation = false,
                keepScreenAwake = false,
                pauseImageUri = "file:///tmp/pause.png",
            ),
            audioSettings = AudioSettings(
                enableMicrophone = false,
                enableSystemAudio = true,
                bitrate = 192_000,
                sampleRate = 48_000,
                stereo = true,
            ),
            streamMetadata = StreamMetadata(
                title = "Desktop Test",
                description = "Multiplatform codec test",
                privacyStatus = PrivacyStatus.UNLISTED,
                latencyMode = LatencyMode.ULTRA_LOW,
            ),
        )

        assertEquals(settings, SettingsJsonCodec.decode(SettingsJsonCodec.encode(settings)))
    }

    @Test
    fun settingsDecode_invalidJson_fallsBackToDefaults() {
        assertEquals(AppSettings(), SettingsJsonCodec.decode("{invalid"))
    }

    @Test
    fun destinationRoundTrip_preservesAllFields() {
        val destinations = listOf(
            Destination(
                id = "d1",
                name = "Primary",
                rtmpUrl = "rtmps://live.example.com/app",
                streamKey = "secret-key",
                enabled = false,
                colorHex = "#10B981",
            ),
        )

        assertEquals(destinations, DestinationJsonCodec.decode(DestinationJsonCodec.encode(destinations)))
    }
}
