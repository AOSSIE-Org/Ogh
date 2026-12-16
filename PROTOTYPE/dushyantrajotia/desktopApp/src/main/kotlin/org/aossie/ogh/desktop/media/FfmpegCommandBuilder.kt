package org.aossie.ogh.desktop.media

import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.VideoSettings

/** Builds single-encode FFmpeg arguments, parses telemetry, and redacts sensitive RTMP URLs. */
object FfmpegCommandBuilder {

    fun buildSingleEncodeTeeCommand(
        ffmpegBinary: String,
        videoSettings: VideoSettings,
        audioSettings: AudioSettings,
        audioPort: Int,
        endpoints: List<String>,
        useTeeMuxer: Boolean = true,
    ): List<String> {
        require(endpoints.isNotEmpty()) { "At least one destination endpoint is required" }
        val width = videoSettings.resolution.width
        val height = videoSettings.resolution.height
        val fps = videoSettings.fps.coerceAtLeast(1)
        val gop = (fps * 2).coerceAtLeast(fps)
        val channels = if (audioSettings.stereo) 2 else 1

        val args = mutableListOf(
            ffmpegBinary,
            "-y",
            "-hide_banner",
            "-loglevel",
            "warning",
            "-stats",
            "-f",
            "rawvideo",
            "-pix_fmt",
            "bgra",
            "-s",
            "${width}x$height",
            "-r",
            fps.toString(),
            "-i",
            "pipe:0",
            "-f",
            "s16le",
            "-ar",
            audioSettings.sampleRate.toString(),
            "-ac",
            channels.toString(),
            "-i",
            "tcp://127.0.0.1:$audioPort",
            "-map",
            "0:v",
            "-map",
            "1:a",
            "-c:v",
            "libx264",
            "-preset",
            "ultrafast",
            "-tune",
            "zerolatency",
            "-pix_fmt",
            "yuv420p",
            "-b:v",
            videoSettings.bitrate.toString(),
            "-maxrate",
            videoSettings.bitrate.toString(),
            "-bufsize",
            (videoSettings.bitrate * 2).toString(),
            "-g",
            gop.toString(),
            "-flags",
            "+global_header",
            "-c:a",
            "aac",
            "-b:a",
            audioSettings.bitrate.toString(),
            "-ar",
            audioSettings.sampleRate.toString(),
            "-ac",
            channels.toString(),
        )

        if (useTeeMuxer) {
            val teeSpec = endpoints.joinToString("|") { endpoint ->
                "[f=flv:onfail=ignore]${escapeTeeTarget(endpoint)}"
            }
            args += listOf("-f", "tee", teeSpec)
        } else {
            args += listOf("-f", "flv", endpoints.first())
        }
        return args
    }

    internal fun escapeTeeTarget(target: String): String = buildString(target.length) {
        target.forEach { ch ->
            if (ch == '\\' || ch == '|' || ch == '[' || ch == ']') {
                append('\\')
            }
            append(ch)
        }
    }
}

/** Strips RTMP endpoints and stream keys from FFmpeg stderr lines before logging or UI display. */
object FfmpegLogRedactor {

    private val rtmpUrlRegex = Regex("""rtmps?://[^\s'"\]]+""", RegexOption.IGNORE_CASE)

    fun redact(line: String, sensitiveEndpoints: Collection<String>): String {
        var sanitized = line
        sensitiveEndpoints
            .filter(String::isNotBlank)
            .sortedByDescending(String::length)
            .forEach { endpoint ->
                sanitized = sanitized.replace(endpoint, "[redacted-endpoint]")
                val lastSlash = endpoint.lastIndexOf('/')
                if (lastSlash in 1 until endpoint.length - 1) {
                    val key = endpoint.substring(lastSlash + 1)
                    if (key.length >= 4) {
                        sanitized = sanitized.replace(key, "[redacted-key]")
                    }
                }
            }
        return rtmpUrlRegex.replace(sanitized, "[redacted-rtmp-url]")
    }
}

/** Extracts current output bitrate (bps) from FFmpeg stderr progress lines. */
object FfmpegTelemetryParser {

    private val bitrateRegex = Regex("""bitrate=\s*([0-9]+(?:\.[0-9]+)?)\s*kbits/s""")

    fun parseBitrateBps(line: String): Long? {
        val match = bitrateRegex.find(line) ?: return null
        val kbps = match.groupValues[1].toDoubleOrNull() ?: return null
        return (kbps * 1000.0).toLong().coerceAtLeast(0L)
    }

    fun classifyFailure(redactedLine: String): String? {
        val lower = redactedLine.lowercase()
        return when {
            "connection refused" in lower -> "Destination refused RTMP connection"
            "timed out" in lower -> "RTMP connection timed out"
            "could not resolve" in lower || "name or service not known" in lower ||
                "getaddrinfo" in lower -> "Could not resolve RTMP hostname"
            "403" in lower || "unauthorized" in lower || "auth" in lower && "fail" in lower ->
                "RTMP authentication failed"
            "broken pipe" in lower || "connection reset" in lower ||
                "end of file" in lower -> "RTMP connection lost"
            "all outputs failed" in lower || "tee" in lower && "error" in lower ->
                "All RTMP destinations failed"
            else -> null
        }
    }
}

