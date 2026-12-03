package org.aossie.ogh

import com.ogh.shared.domain.AppSettings
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.RuntimeConfig
import com.ogh.shared.domain.VideoSettings
import org.aossie.ogh.data.SettingsJsonCodec
import org.aossie.ogh.viewmodel.StreamViewModel
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ConfigRegressionTest {

    @Test
    fun settingsDecode_rejectsNonPositiveOrUnsupportedNumericValues() {
        val corruptNumeric = """
            {
              "schemaVersion": 1,
              "video": { "fps": -1, "bitrate": 0 },
              "audio": { "bitrate": -128, "sampleRate": 0 }
            }
        """.trimIndent()

        val decoded = SettingsJsonCodec.decode(corruptNumeric)
        val defaults = AppSettings()

        assertEquals(defaults.videoSettings.fps, decoded.videoSettings.fps)
        assertEquals(defaults.videoSettings.bitrate, decoded.videoSettings.bitrate)
        assertEquals(defaults.audioSettings.bitrate, decoded.audioSettings.bitrate)
        assertEquals(defaults.audioSettings.sampleRate, decoded.audioSettings.sampleRate)
        assertEquals(emptyList(), RuntimeConfig.validateAppSettings(decoded))
    }

    @Test
    fun settingsDecode_rejectsUnsupportedPositivePresetValues() {
        val unsupportedPresets = """
            {
              "schemaVersion": 1,
              "video": { "fps": 45, "bitrate": 123456 },
              "audio": { "bitrate": 12345, "sampleRate": 22050 }
            }
        """.trimIndent()

        val decoded = SettingsJsonCodec.decode(unsupportedPresets)
        val defaults = AppSettings()

        assertEquals(defaults.videoSettings.fps, decoded.videoSettings.fps)
        assertEquals(defaults.videoSettings.bitrate, decoded.videoSettings.bitrate)
        assertEquals(defaults.audioSettings.bitrate, decoded.audioSettings.bitrate)
        assertEquals(defaults.audioSettings.sampleRate, decoded.audioSettings.sampleRate)
        assertEquals(emptyList(), RuntimeConfig.validateAppSettings(decoded))
    }

    @Test
    fun settingsDecode_rejectsUnsupportedSchemaVersion() {
        val futureSchema = """
            {
              "schemaVersion": 99,
              "video": { "fps": 60, "bitrate": 6000000 }
            }
        """.trimIndent()

        assertEquals(AppSettings(), SettingsJsonCodec.decode(futureSchema))
    }

    @Test
    fun streamViewModel_validateForStreaming_rejectsInvalidEncoderSettings() {
        val vm = StreamViewModel()
        vm.addDestination("Primary", "rtmps://example.com/live", "key")
        vm.updateVideoSettings(VideoSettings(fps = 45))

        val videoError = vm.validateForStreaming()
        assertNotNull(videoError)
        assertTrue("FPS" in videoError)

        vm.updateVideoSettings(VideoSettings())
        vm.updateAudioSettings(AudioSettings(sampleRate = 22_050))

        val audioError = vm.validateForStreaming()
        assertNotNull(audioError)
        assertTrue("sample rate" in audioError)
    }
}
