package org.aossie.ogh.desktop

import com.ogh.shared.domain.AppSettings
import com.ogh.shared.domain.LatencyMode
import com.ogh.shared.domain.PrivacyStatus
import com.ogh.shared.domain.Resolution
import com.ogh.shared.domain.StreamMetadata
import com.ogh.shared.domain.VideoSettings
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class DesktopSettingsStoreTest {

    @Test
    fun configDirectory_respectsOsAndEnvOverrides() {
        assertEquals(
            Paths.get("/tmp/xdg-config", "ogh"),
            DesktopPaths.configDirectory(
                osName = "Linux",
                env = mapOf("XDG_CONFIG_HOME" to "/tmp/xdg-config"),
                userHome = "/home/user",
            ),
        )
        assertEquals(
            Paths.get("/home/user", ".config", "ogh"),
            DesktopPaths.configDirectory(
                osName = "Linux",
                env = emptyMap(),
                userHome = "/home/user",
            ),
        )
        assertEquals(
            Paths.get("C:\\Users\\demo\\AppData\\Roaming", "Ogh"),
            DesktopPaths.configDirectory(
                osName = "Windows 11",
                env = mapOf("APPDATA" to "C:\\Users\\demo\\AppData\\Roaming"),
                userHome = "C:\\Users\\demo",
            ),
        )
    }

    @Test
    fun saveAndLoad_roundTripsPersistedSettings() = runTest {
        val tempDir = Files.createTempDirectory("ogh-desktop-store-test")
        try {
            val store = DesktopSettingsStore(tempDir.resolve("nested").resolve("app_settings.json"))
            assertEquals(AppSettings(), store.load())

            val expected = AppSettings(
                videoSettings = VideoSettings(
                    resolution = Resolution.FHD_1080,
                    fps = 60,
                    bitrate = 8_000_000,
                ),
                streamMetadata = StreamMetadata(
                    title = "Desktop Test",
                    description = "Saved locally",
                    privacyStatus = PrivacyStatus.UNLISTED,
                    latencyMode = LatencyMode.LOW,
                ),
            )
            store.save(expected)
            assertEquals(expected, store.load())
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun load_corruptJson_fallsBackToDefaults() = runTest {
        val tempDir = Files.createTempDirectory("ogh-desktop-corrupt-test")
        try {
            val file = tempDir.resolve("app_settings.json")
            Files.writeString(file, "{not-valid-json", StandardCharsets.UTF_8)
            val store = DesktopSettingsStore(file)
            assertEquals(AppSettings(), store.load())
            assertFalse(store.lastLoadFailed)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun load_unreadablePath_marksLastLoadFailed() = runTest {
        val tempDir = Files.createTempDirectory("ogh-desktop-unreadable-test")
        try {
            val directoryAtFilePath = Files.createDirectory(tempDir.resolve("app_settings.json"))
            val store = DesktopSettingsStore(directoryAtFilePath)
            assertEquals(AppSettings(), store.load())
            assertTrue(store.lastLoadFailed)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}
