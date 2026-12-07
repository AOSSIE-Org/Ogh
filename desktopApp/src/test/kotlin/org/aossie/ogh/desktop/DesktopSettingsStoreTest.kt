package org.aossie.ogh.desktop

import com.ogh.shared.domain.AppSettings
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.LatencyMode
import com.ogh.shared.domain.PrivacyStatus
import com.ogh.shared.domain.Resolution
import com.ogh.shared.domain.StreamMetadata
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest
import org.aossie.ogh.desktop.data.DesktopSettingsStore

class DesktopSettingsStoreTest {

    private lateinit var tempDir: Path

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("ogh-settings-test")
    }

    @AfterTest
    fun tearDown() {
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun load_missingFile_returnsDefaults() = runTest {
        val store = DesktopSettingsStore(tempDir.resolve("settings.json"))
        assertEquals(AppSettings(), store.load())
    }

    @Test
    fun saveAndLoad_roundTripsAllSettings() = runTest {
        val store = DesktopSettingsStore(tempDir.resolve("nested/settings.json"))
        val expected = AppSettings(
            videoSettings = VideoSettings(
                source = VideoSource.BACK_CAMERA,
                resolution = Resolution.FHD_1080,
                fps = 60,
                bitrate = 6_000_000,
                lockOrientation = false,
                keepScreenAwake = false,
                pauseImageUri = "/tmp/pause.png",
            ),
            audioSettings = AudioSettings(
                enableMicrophone = false,
                enableSystemAudio = true,
                bitrate = 128_000,
                sampleRate = 44_100,
                stereo = true,
            ),
            streamMetadata = StreamMetadata(
                title = "Desktop Test",
                description = "Live broadcast",
                privacyStatus = PrivacyStatus.UNLISTED,
                latencyMode = LatencyMode.ULTRA_LOW,
            ),
        )

        store.save(expected)
        assertEquals(expected, store.load())
    }

    @Test
    fun load_corruptJson_fallsBackToDefaults() = runTest {
        val file = tempDir.resolve("settings.json")
        Files.writeString(file, "{corrupt json")
        val store = DesktopSettingsStore(file)

        assertEquals(AppSettings(), store.load())
    }
}
