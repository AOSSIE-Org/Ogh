package org.aossie.ogh.desktop.data

import com.ogh.shared.data.AppSettingsStore
import com.ogh.shared.data.SettingsJsonCodec
import com.ogh.shared.domain.AppSettings
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.aossie.ogh.desktop.platform.DesktopPaths

class DesktopSettingsStore(
    private val settingsFile: Path = DesktopPaths.settingsFile(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : AppSettingsStore {

    override suspend fun load(): AppSettings = withContext(ioDispatcher) {
        if (!Files.exists(settingsFile)) return@withContext AppSettings()
        runCatching {
            val encoded = Files.readString(settingsFile, StandardCharsets.UTF_8)
            SettingsJsonCodec.decode(encoded)
        }.getOrDefault(AppSettings())
    }

    override suspend fun save(settings: AppSettings) {
        withContext(ioDispatcher) {
            DesktopPaths.writeStringAtomically(settingsFile, SettingsJsonCodec.encode(settings))
        }
    }
}
