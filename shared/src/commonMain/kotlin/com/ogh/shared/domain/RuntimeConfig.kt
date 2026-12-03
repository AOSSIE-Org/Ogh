package com.ogh.shared.domain

/**
 * Centralized provider endpoints, OAuth parameters, and polling defaults.
 */
data class ProviderEndpointConfig(
    val youtubeAuthUrl: String = "https://accounts.google.com/o/oauth2/v2/auth",
    val youtubeTokenUrl: String = "https://oauth2.googleapis.com/token",
    val youtubeRevocationUrl: String = "https://oauth2.googleapis.com/revoke",
    val youtubeApiBaseUrl: String = "https://www.googleapis.com/youtube/v3",
    val youtubeScopes: List<String> = listOf("https://www.googleapis.com/auth/youtube"),
    val oauthRedirectUri: String = "org.aossie.ogh:/oauth2callback",
    val twitchIdentityBaseUrl: String = "https://id.twitch.tv/oauth2",
    val twitchHelixBaseUrl: String = "https://api.twitch.tv/helix",
    val twitchRtmpIngestBaseUrl: String = "rtmp://live.twitch.tv/app",
    val twitchScopes: List<String> = listOf("channel:read:stream_key"),
    val twitchDefaultPollIntervalSeconds: Long = 5L,
    val twitchSlowDownIncrementSeconds: Long = 5L,
)

/**
 * Centralized encoder presets and non-user runtime defaults.
 */
data class EncoderDefaultsConfig(
    val defaultStreamTitle: String = "Ogh Live",
    val defaultVideoResolution: Resolution = Resolution.HD_720,
    val defaultVideoFps: Int = 30,
    val defaultVideoBitrate: Int = 2_500_000,
    val defaultAudioBitrate: Int = 128_000,
    val defaultAudioSampleRate: Int = 44_100,
    val defaultAudioStereo: Boolean = false,
    val forceRenderFps: Int = 15,
    val supportedFrameRates: List<Int> = listOf(15, 24, 25, 30, 50, 60),
    val supportedVideoBitrates: List<Int> = listOf(
        800_000,
        1_500_000,
        2_500_000,
        4_500_000,
        6_000_000,
        8_000_000,
        12_000_000,
        20_000_000,
        35_000_000,
    ),
    val supportedAudioBitrates: List<Int> = listOf(
        64_000,
        96_000,
        128_000,
        160_000,
        192_000,
        256_000,
        320_000,
    ),
    val supportedAudioSampleRates: List<Int> = listOf(32_000, 44_100, 48_000),
)

/**
 * Single typed source of truth for application runtime configuration and validation.
 */
object RuntimeConfig {
    val providers = ProviderEndpointConfig()
    val encoder = EncoderDefaultsConfig()

    fun validateProviders(config: ProviderEndpointConfig = providers): List<String> {
        val errors = mutableListOf<String>()
        listOf(
            "youtubeAuthUrl" to config.youtubeAuthUrl,
            "youtubeTokenUrl" to config.youtubeTokenUrl,
            "youtubeRevocationUrl" to config.youtubeRevocationUrl,
            "youtubeApiBaseUrl" to config.youtubeApiBaseUrl,
            "twitchIdentityBaseUrl" to config.twitchIdentityBaseUrl,
            "twitchHelixBaseUrl" to config.twitchHelixBaseUrl,
        ).forEach { (name, url) ->
            val host = url.removePrefix("https://").substringBefore("/")
            if (!url.startsWith("https://") || url.any(Char::isWhitespace) || host.isBlank()) {
                errors += "$name must use HTTPS"
            }
        }
        val ingestHost = config.twitchRtmpIngestBaseUrl.substringAfter("://", "").substringBefore("/")
        if ((!config.twitchRtmpIngestBaseUrl.startsWith("rtmp://") &&
                !config.twitchRtmpIngestBaseUrl.startsWith("rtmps://")) ||
            config.twitchRtmpIngestBaseUrl.any(Char::isWhitespace) ||
            ingestHost.isBlank()
        ) {
            errors += "twitchRtmpIngestBaseUrl must use rtmp:// or rtmps://"
        }
        val redirectScheme = config.oauthRedirectUri.substringBefore(":/", "")
        if (config.oauthRedirectUri.isBlank() ||
            config.oauthRedirectUri.any(Char::isWhitespace) ||
            !config.oauthRedirectUri.contains(":/") ||
            redirectScheme.isBlank()
        ) {
            errors += "oauthRedirectUri is invalid"
        }
        if (config.youtubeScopes.isEmpty() || config.youtubeScopes.any(String::isBlank)) {
            errors += "youtubeScopes must be non-empty"
        }
        if (config.twitchScopes.isEmpty() || config.twitchScopes.any(String::isBlank)) {
            errors += "twitchScopes must be non-empty"
        }
        if (config.twitchDefaultPollIntervalSeconds <= 0) {
            errors += "twitchDefaultPollIntervalSeconds must be positive"
        }
        if (config.twitchSlowDownIncrementSeconds <= 0) {
            errors += "twitchSlowDownIncrementSeconds must be positive"
        }
        return errors
    }

    fun validateEncoder(config: EncoderDefaultsConfig = encoder): List<String> {
        val errors = mutableListOf<String>()
        if (config.defaultStreamTitle.isBlank()) {
            errors += "defaultStreamTitle must not be blank"
        }
        if (config.forceRenderFps <= 0) {
            errors += "forceRenderFps must be positive"
        }
        if (config.supportedFrameRates.isEmpty() || config.supportedFrameRates.any { it <= 0 }) {
            errors += "supportedFrameRates must contain positive values"
        } else if (config.supportedFrameRates.distinct().size != config.supportedFrameRates.size) {
            errors += "supportedFrameRates must not contain duplicates"
        }
        if (config.supportedVideoBitrates.isEmpty() || config.supportedVideoBitrates.any { it <= 0 }) {
            errors += "supportedVideoBitrates must contain positive values"
        } else if (config.supportedVideoBitrates.distinct().size != config.supportedVideoBitrates.size) {
            errors += "supportedVideoBitrates must not contain duplicates"
        }
        if (config.supportedAudioBitrates.isEmpty() || config.supportedAudioBitrates.any { it <= 0 }) {
            errors += "supportedAudioBitrates must contain positive values"
        } else if (config.supportedAudioBitrates.distinct().size != config.supportedAudioBitrates.size) {
            errors += "supportedAudioBitrates must not contain duplicates"
        }
        if (config.supportedAudioSampleRates.isEmpty() || config.supportedAudioSampleRates.any { it <= 0 }) {
            errors += "supportedAudioSampleRates must contain positive values"
        } else if (config.supportedAudioSampleRates.distinct().size != config.supportedAudioSampleRates.size) {
            errors += "supportedAudioSampleRates must not contain duplicates"
        }
        if (config.defaultVideoFps !in config.supportedFrameRates) {
            errors += "defaultVideoFps must be in supportedFrameRates"
        }
        if (config.defaultVideoBitrate !in config.supportedVideoBitrates) {
            errors += "defaultVideoBitrate must be in supportedVideoBitrates"
        }
        if (config.defaultAudioBitrate !in config.supportedAudioBitrates) {
            errors += "defaultAudioBitrate must be in supportedAudioBitrates"
        }
        if (config.defaultAudioSampleRate !in config.supportedAudioSampleRates) {
            errors += "defaultAudioSampleRate must be in supportedAudioSampleRates"
        }
        return errors
    }

    fun validateAppSettings(settings: AppSettings): List<String> =
        validateAppSettings(settings.videoSettings, settings.audioSettings)

    fun validateAppSettings(
        videoSettings: VideoSettings,
        audioSettings: AudioSettings,
    ): List<String> {
        val errors = mutableListOf<String>()
        if (videoSettings.fps !in encoder.supportedFrameRates) {
            errors += "Unsupported video FPS: ${videoSettings.fps}"
        }
        if (videoSettings.bitrate !in encoder.supportedVideoBitrates) {
            errors += "Unsupported video bitrate: ${videoSettings.bitrate}"
        }
        if (videoSettings.pauseImageUri?.isBlank() == true) {
            errors += "pauseImageUri must be null or non-blank"
        }
        if (audioSettings.bitrate !in encoder.supportedAudioBitrates) {
            errors += "Unsupported audio bitrate: ${audioSettings.bitrate}"
        }
        if (audioSettings.sampleRate !in encoder.supportedAudioSampleRates) {
            errors += "Unsupported audio sample rate: ${audioSettings.sampleRate}"
        }
        return errors
    }

    fun requireValidConfiguration() {
        val errors = validateProviders() + validateEncoder()
        check(errors.isEmpty()) {
            "Invalid runtime configuration: ${errors.joinToString("; ")}"
        }
    }
}
