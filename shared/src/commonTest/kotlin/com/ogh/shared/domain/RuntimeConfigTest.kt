package com.ogh.shared.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RuntimeConfigTest {

    @Test
    fun defaultProviders_passValidation() {
        assertEquals(emptyList(), RuntimeConfig.validateProviders())
    }

    @Test
    fun defaultEncoder_passValidation() {
        assertEquals(emptyList(), RuntimeConfig.validateEncoder())
    }

    @Test
    fun requireValidConfiguration_passesForDefaults() {
        RuntimeConfig.requireValidConfiguration()
    }

    @Test
    fun validateProviders_rejectsInsecureMissingOrInvalidValues() {
        val invalid = ProviderEndpointConfig(
            youtubeAuthUrl = "http://accounts.google.com/o/oauth2/v2/auth",
            twitchRtmpIngestBaseUrl = "https://live.twitch.tv/app",
            oauthRedirectUri = ":/oauth2callback",
            youtubeScopes = emptyList(),
            twitchDefaultPollIntervalSeconds = 0L,
            twitchSlowDownIncrementSeconds = 0L,
        )

        val errors = RuntimeConfig.validateProviders(invalid)
        assertTrue(errors.any { "youtubeAuthUrl" in it })
        assertTrue(errors.any { "twitchRtmpIngestBaseUrl" in it })
        assertTrue(errors.any { "oauthRedirectUri" in it })
        assertTrue(errors.any { "youtubeScopes" in it })
        assertTrue(errors.any { "twitchDefaultPollIntervalSeconds" in it })
        assertTrue(errors.any { "twitchSlowDownIncrementSeconds" in it })
    }

    @Test
    fun validateEncoder_rejectsBlankOrUnsupportedDefaults() {
        val invalid = EncoderDefaultsConfig(
            defaultStreamTitle = "   ",
            defaultVideoFps = 999,
            defaultVideoBitrate = 123,
            defaultAudioBitrate = 123,
            defaultAudioSampleRate = 123,
            forceRenderFps = 0,
        )

        val errors = RuntimeConfig.validateEncoder(invalid)
        assertTrue(errors.any { "defaultStreamTitle" in it })
        assertTrue(errors.any { "defaultVideoFps" in it })
        assertTrue(errors.any { "defaultVideoBitrate" in it })
        assertTrue(errors.any { "defaultAudioBitrate" in it })
        assertTrue(errors.any { "defaultAudioSampleRate" in it })
        assertTrue(errors.any { "forceRenderFps" in it })
    }

    @Test
    fun defaultAppSettings_passValidation() {
        assertEquals(emptyList(), RuntimeConfig.validateAppSettings(AppSettings()))
    }

    @Test
    fun validateAppSettings_rejectsUnsupportedOrNonPositiveValues() {
        val invalid = AppSettings(
            videoSettings = VideoSettings(fps = 0, bitrate = -1, pauseImageUri = "   "),
            audioSettings = AudioSettings(bitrate = 12_345, sampleRate = 22_050),
        )

        val errors = RuntimeConfig.validateAppSettings(invalid)
        assertEquals(5, errors.size)
    }

    @Test
    fun validateProviders_rejectsWhitespaceOrMissingHost() {
        val invalid = ProviderEndpointConfig(
            youtubeAuthUrl = "https://",
            twitchHelixBaseUrl = "https://api.twitch.tv/helix ",
            twitchRtmpIngestBaseUrl = "rtmp://",
            oauthRedirectUri = "org.aossie.ogh:/oauth2 callback",
        )

        val errors = RuntimeConfig.validateProviders(invalid)
        assertTrue(errors.any { "youtubeAuthUrl" in it })
        assertTrue(errors.any { "twitchHelixBaseUrl" in it })
        assertTrue(errors.any { "twitchRtmpIngestBaseUrl" in it })
        assertTrue(errors.any { "oauthRedirectUri" in it })
    }

    @Test
    fun validateEncoder_rejectsDuplicatePresetValues() {
        val invalid = EncoderDefaultsConfig(
            supportedFrameRates = listOf(30, 30),
            supportedAudioSampleRates = listOf(44_100, 44_100),
        )

        val errors = RuntimeConfig.validateEncoder(invalid)
        assertTrue(errors.any { "supportedFrameRates" in it && "duplicates" in it })
        assertTrue(errors.any { "supportedAudioSampleRates" in it && "duplicates" in it })
    }
}
