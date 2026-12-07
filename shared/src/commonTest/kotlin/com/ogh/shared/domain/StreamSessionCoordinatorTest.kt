package com.ogh.shared.domain

import com.ogh.shared.data.AppSettingsStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class StreamSessionCoordinatorTest {

    @Test
    fun platformCapabilities_reflectVideoSourceAvailability() {
        val empty = PlatformCapabilities(supportedVideoSources = emptySet())
        assertFalse(empty.canStartStream)
        assertFalse(empty.supportsVideoSource(VideoSource.SCREEN))

        val desktopWithScreen = PlatformCapabilities(
            supportedVideoSources = setOf(VideoSource.SCREEN),
            providerSupport = mapOf(
                StreamingProvider.YOUTUBE to ProviderCapability(supported = false, reason = "Unavailable"),
            ),
        )
        assertTrue(desktopWithScreen.canStartStream)
        assertTrue(desktopWithScreen.supportsVideoSource(VideoSource.SCREEN))
        assertFalse(desktopWithScreen.supportsVideoSource(VideoSource.FRONT_CAMERA))
        assertFalse(desktopWithScreen.providerCapability(StreamingProvider.YOUTUBE).supported)
        assertTrue(desktopWithScreen.providerCapability(StreamingProvider.TWITCH).supported)
    }

    @Test
    fun preparingSession_locksConfigurationAndRejectsMutations() {
        val coordinator = StreamSessionCoordinator(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )
        assertNull(coordinator.addDestination("Main", "rtmps://example.com/live", "key"))
        val originalVideo = coordinator.videoSettings.value

        assertTrue(coordinator.beginPreparing())
        assertNotNull(coordinator.addDestination("Second", "rtmps://other.example/live", "key"))
        coordinator.updateVideoSettings(originalVideo.copy(fps = 60))

        assertEquals(1, coordinator.destinationRepository.count())
        assertEquals(originalVideo, coordinator.videoSettings.value)
    }

    @Test
    fun userStop_precedesLateDisconnectCallback() {
        val coordinator = StreamSessionCoordinator(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )
        coordinator.onConnectionSuccess()
        coordinator.markStoppedByUser()
        coordinator.onDisconnect()

        assertEquals(StreamState.STOPPED, coordinator.streamState.value)
        assertEquals("Stream stopped", coordinator.statusMessage.value)
    }

    @Test
    fun userStop_ignoresLateConnectionBitrateAndAuthCallbacks() {
        val coordinator = StreamSessionCoordinator(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            clockMs = { 5_000L },
        )
        coordinator.onConnectionSuccess()
        coordinator.markStoppedByUser()
        coordinator.onConnectionStarted()
        coordinator.onNewBitrate(2_500_000L)
        coordinator.onAuthSuccess()

        assertEquals(StreamState.STOPPED, coordinator.streamState.value)
        assertEquals("Stream stopped", coordinator.statusMessage.value)
        assertEquals(StreamingStats(), coordinator.streamingStats.value)
    }

    @Test
    fun enabledEndpoints_mergesManualAndResolvedProviderEndpoints() {
        val store = object : AppSettingsStore {
            override suspend fun load(): AppSettings = AppSettings()
            override suspend fun save(settings: AppSettings) = Unit
        }
        val coordinator = StreamSessionCoordinator(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            settingsStore = store,
        )
        coordinator.addDestination("Manual", "rtmp://example.com/live", "secret")
        coordinator.addProviderDestination(StreamingProvider.TWITCH)
        coordinator.setProviderEndpoints(
            mapOf(DestinationType.TWITCH_OAUTH to "rtmp://live.twitch.tv/app/key"),
        )

        assertEquals(
            listOf("rtmp://example.com/live/secret", "rtmp://live.twitch.tv/app/key"),
            coordinator.enabledStreamEndpoints(),
        )
    }
}
