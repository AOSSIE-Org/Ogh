package org.aossie.ogh.desktop

import com.ogh.shared.data.AppSettingsStore
import com.ogh.shared.data.SettingsJsonCodec
import com.ogh.shared.domain.AppSettings
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * File-backed settings store for desktop environments using [SettingsJsonCodec].
 *
 * Writes atomically via a temporary sibling file so abrupt termination never corrupts
 * existing preferences. Contains only non-secret configuration.
 */
class DesktopSettingsStore(
    private val settingsFile: Path = DesktopPaths.configDirectory().resolve("app_settings.json"),
) : AppSettingsStore {

    /**
     * True when the most recent [load] encountered an existing settings file that
     * could not be read, so callers must not overwrite it with fallback defaults.
     */
    @Volatile
    var lastLoadFailed: Boolean = false
        private set

    override suspend fun load(): AppSettings = withContext(Dispatchers.IO) {
        if (!Files.exists(settingsFile)) {
            lastLoadFailed = false
            return@withContext AppSettings()
        }
        try {
            val content = Files.readString(settingsFile, StandardCharsets.UTF_8)
            lastLoadFailed = false
            SettingsJsonCodec.decode(content)
        } catch (error: Exception) {
            lastLoadFailed = true
            LOGGER.log(Level.WARNING, "Failed to read desktop settings; using defaults without overwriting", error)
            AppSettings()
        }
    }

    override suspend fun save(settings: AppSettings) {
        withContext(Dispatchers.IO) {
            val parent = settingsFile.parent
            if (parent != null) {
                Files.createDirectories(parent)
            }
            val encoded = SettingsJsonCodec.encode(settings)
            val tempFile = Files.createTempFile(parent, "app_settings", ".tmp")
            try {
                Files.writeString(tempFile, encoded, StandardCharsets.UTF_8)
                try {
                    Files.move(
                        tempFile,
                        settingsFile,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(tempFile, settingsFile, StandardCopyOption.REPLACE_EXISTING)
                }
            } catch (error: IOException) {
                Files.deleteIfExists(tempFile)
                throw error
            }
        }
    }

    private companion object {
        val LOGGER: Logger = Logger.getLogger(DesktopSettingsStore::class.java.name)
    }
}
