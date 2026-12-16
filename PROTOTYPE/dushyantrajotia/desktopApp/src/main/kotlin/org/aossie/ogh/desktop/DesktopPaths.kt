package org.aossie.ogh.desktop

import java.nio.file.Path
import java.nio.file.Paths

/** Resolves OS-appropriate local directories for non-secret desktop configuration. */
object DesktopPaths {

    fun configDirectory(
        osName: String = System.getProperty("os.name").orEmpty(),
        env: Map<String, String> = System.getenv(),
        userHome: String = System.getProperty("user.home").orEmpty(),
    ): Path {
        val normalizedOs = osName.lowercase()
        return when {
            normalizedOs.contains("win") -> {
                val appData = env["APPDATA"]?.takeIf(String::isNotBlank)
                if (appData != null) {
                    Paths.get(appData, "Ogh")
                } else {
                    Paths.get(userHome, "AppData", "Roaming", "Ogh")
                }
            }
            else -> {
                val xdgConfig = env["XDG_CONFIG_HOME"]?.takeIf(String::isNotBlank)
                if (xdgConfig != null) {
                    Paths.get(xdgConfig, "ogh")
                } else {
                    Paths.get(userHome, ".config", "ogh")
                }
            }
        }
    }
}
