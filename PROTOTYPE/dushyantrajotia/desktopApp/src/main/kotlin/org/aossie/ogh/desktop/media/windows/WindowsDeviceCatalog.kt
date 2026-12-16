package org.aossie.ogh.desktop.media.windows

import com.ogh.shared.domain.VideoSource
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.TargetDataLine

data class WindowsMediaDevices(
    val cameras: List<String>,
    val microphones: List<String>,
    val loopbackAudioDevices: List<String>,
) {
    fun cameraDeviceFor(source: VideoSource): String? = when (source) {
        VideoSource.BACK_CAMERA -> cameras.firstOrNull()
        VideoSource.FRONT_CAMERA -> cameras.getOrNull(1)
        VideoSource.SCREEN -> null
    }

    fun videoSources(): List<VideoSource> = buildList {
        add(VideoSource.SCREEN)
        if (cameras.isNotEmpty()) add(VideoSource.BACK_CAMERA)
        if (cameras.size > 1) add(VideoSource.FRONT_CAMERA)
    }
}

/**
 * Enumerates Windows DirectShow video/audio capture devices via FFmpeg plus
 * JavaSound capture mixers, identifying loopback endpoints explicitly.
 */
object WindowsDeviceCatalog {

    private val quotedDeviceRegex = Regex("""\[dshow[^\]]*]\s+"([^"]+)"(?:\s+\((video|audio|none)\))?""")
    private val loopbackKeywords = listOf(
        "stereo mix",
        "loopback",
        "what u hear",
        "wave out",
        "vb-audio",
        "cable output",
        "voicemeeter",
    )

    fun enumerate(ffmpegBinary: String): WindowsMediaDevices {
        val dshowOutput = runCatching {
            val proc = ProcessBuilder(
                ffmpegBinary,
                "-hide_banner",
                "-f",
                "dshow",
                "-list_devices",
                "true",
                "-i",
                "dummy",
            )
                .redirectErrorStream(true)
                .start()
            val text = BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8))
                .use { it.readText() }
            proc.waitFor(5, TimeUnit.SECONDS)
            if (proc.isAlive) proc.destroyForcibly()
            text
        }.getOrDefault("")

        val parsed = parseDshowDeviceList(dshowOutput)
        val javaMics = enumerateJavaSoundInputNames()
        val mergedAudio = (parsed.second + javaMics)
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinctBy(String::lowercase)

        val loopbacks = mergedAudio.filter(::isLoopbackDeviceName)
        val mics = mergedAudio.filterNot(::isLoopbackDeviceName)

        return WindowsMediaDevices(
            cameras = parsed.first,
            microphones = mics,
            loopbackAudioDevices = loopbacks,
        )
    }

    /**
     * Parses FFmpeg DirectShow `-list_devices true` output across FFmpeg 4/5/6/7/8 formats.
     * Returns `(videoDevices, audioDevices)` ignoring `Alternative name` lines.
     */
    internal fun parseDshowDeviceList(output: String): Pair<List<String>, List<String>> {
        val videos = mutableListOf<String>()
        val audios = mutableListOf<String>()
        var legacySection: String? = null

        output.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.contains("Alternative name", ignoreCase = true)) return@forEach

            when {
                line.contains("DirectShow video devices", ignoreCase = true) -> {
                    legacySection = "video"
                    return@forEach
                }
                line.contains("DirectShow audio devices", ignoreCase = true) -> {
                    legacySection = "audio"
                    return@forEach
                }
            }

            val match = quotedDeviceRegex.find(line) ?: return@forEach
            val name = match.groupValues[1].trim()
            if (name.isEmpty()) return@forEach

            val explicitKind = match.groupValues.getOrNull(2)?.lowercase().orEmpty()
            val kind = explicitKind.ifEmpty { legacySection.orEmpty() }
            when (kind) {
                "video" -> if (name !in videos) videos += name
                "audio" -> if (name !in audios) audios += name
            }
        }

        return videos to audios
    }

    internal fun isLoopbackDeviceName(name: String): Boolean {
        val lower = name.lowercase()
        return loopbackKeywords.any { keyword -> keyword in lower }
    }

    private fun enumerateJavaSoundInputNames(): List<String> = runCatching {
        val format = AudioFormat(44_100f, 16, 1, true, false)
        val info = DataLine.Info(TargetDataLine::class.java, format)
        AudioSystem.getMixerInfo().mapNotNull { mixerInfo ->
            val mixer = runCatching { AudioSystem.getMixer(mixerInfo) }.getOrNull() ?: return@mapNotNull null
            if (mixer.isLineSupported(info)) mixerInfo.name else null
        }
    }.getOrDefault(emptyList())
}

