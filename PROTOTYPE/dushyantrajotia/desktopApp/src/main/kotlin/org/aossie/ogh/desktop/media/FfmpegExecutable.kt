package org.aossie.ogh.desktop.media

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** Locates pinned or system-installed FFmpeg binaries without silent fallbacks. */
object FfmpegExecutable {

    fun locate(
        env: Map<String, String> = System.getenv(),
        osName: String = System.getProperty("os.name").orEmpty(),
        appResourcesDir: String? = System.getProperty("compose.application.resources.dir"),
    ): Path? = locateBinary(
        binaryBaseName = "ffmpeg",
        overrideEnvKey = "OGH_FFMPEG_PATH",
        env = env,
        osName = osName,
        appResourcesDir = appResourcesDir,
    )

    fun locateFfprobe(
        env: Map<String, String> = System.getenv(),
        osName: String = System.getProperty("os.name").orEmpty(),
        appResourcesDir: String? = System.getProperty("compose.application.resources.dir"),
    ): Path? = locateBinary(
        binaryBaseName = "ffprobe",
        overrideEnvKey = "OGH_FFPROBE_PATH",
        env = env,
        osName = osName,
        appResourcesDir = appResourcesDir,
    )

    private fun locateBinary(
        binaryBaseName: String,
        overrideEnvKey: String,
        env: Map<String, String>,
        osName: String,
        appResourcesDir: String?,
    ): Path? {
        val isWindows = osName.lowercase().contains("win")
        val fileName = if (isWindows) "$binaryBaseName.exe" else binaryBaseName

        env[overrideEnvKey]?.takeIf(String::isNotBlank)?.let { explicit ->
            val path = Paths.get(explicit)
            if (isUsableExecutable(path, isWindows)) return path
        }

        appResourcesDir?.takeIf(String::isNotBlank)?.let { dir ->
            val candidates = listOf(
                Paths.get(dir, fileName),
                Paths.get(dir, "bin", fileName),
            )
            candidates.firstOrNull { isUsableExecutable(it, isWindows) }?.let { return it }
        }

        val pathEnv = env["PATH"] ?: env["Path"] ?: ""
        val separator = if (isWindows) ";" else ":"
        pathEnv.split(separator)
            .asSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .map { Paths.get(it, fileName) }
            .firstOrNull { isUsableExecutable(it, isWindows) }
            ?.let { return it }

        return null
    }

    private fun isUsableExecutable(path: Path, isWindows: Boolean): Boolean =
        Files.isRegularFile(path) && (isWindows || Files.isExecutable(path))
}

