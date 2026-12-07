package org.aossie.ogh.desktop.platform

import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.util.Locale

enum class DesktopOs {
    LINUX,
    MACOS,
    WINDOWS,
    OTHER,
}

object DesktopPaths {

    fun currentOs(osName: String = System.getProperty("os.name").orEmpty()): DesktopOs {
        val normalized = osName.lowercase(Locale.US)
        return when {
            "linux" in normalized -> DesktopOs.LINUX
            "mac" in normalized || "darwin" in normalized -> DesktopOs.MACOS
            "win" in normalized -> DesktopOs.WINDOWS
            else -> DesktopOs.OTHER
        }
    }

    fun configDirectory(
        os: DesktopOs = currentOs(),
        env: Map<String, String> = System.getenv(),
        userHome: String = System.getProperty("user.home").orEmpty(),
    ): Path {
        val baseDir = when (os) {
            DesktopOs.WINDOWS -> env["APPDATA"]?.takeIf(String::isNotBlank)?.let(Path::of)
                ?: Path.of(userHome, "AppData", "Roaming")
            DesktopOs.MACOS -> Path.of(userHome, "Library", "Application Support")
            DesktopOs.LINUX, DesktopOs.OTHER -> env["XDG_CONFIG_HOME"]?.takeIf(String::isNotBlank)?.let(Path::of)
                ?: Path.of(userHome, ".config")
        }
        return baseDir.resolve("ogh")
    }

    fun settingsFile(configDir: Path = configDirectory()): Path = configDir.resolve("settings.json")

    fun dpapiSecretsFile(configDir: Path = configDirectory()): Path = configDir.resolve("secrets.dpapi.json")

    fun ensurePrivateDirectory(directory: Path) {
        Files.createDirectories(directory)
        setPosixPermissionsQuietly(
            directory,
            setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE,
            ),
        )
    }

    fun restrictFilePermissions(file: Path) {
        setPosixPermissionsQuietly(
            file,
            setOf(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
            ),
        )
    }

    fun writeStringAtomically(target: Path, content: String) {
        val parent = target.parent
        if (parent != null) {
            ensurePrivateDirectory(parent)
        }
        val tempFile = Files.createTempFile(parent, "${target.fileName}-", ".tmp")
        try {
            Files.writeString(tempFile, content, StandardCharsets.UTF_8)
            restrictFilePermissions(tempFile)
            try {
                Files.move(
                    tempFile,
                    target,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tempFile, target, StandardCopyOption.REPLACE_EXISTING)
            }
            restrictFilePermissions(target)
        } finally {
            Files.deleteIfExists(tempFile)
        }
    }

    private fun setPosixPermissionsQuietly(path: Path, permissions: Set<PosixFilePermission>) {
        runCatching {
            if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
                Files.setPosixFilePermissions(path, permissions)
            }
        }
    }
}
