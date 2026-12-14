package com.ogh.shared.ui.navigation

import com.ogh.shared.domain.PlatformCapabilities
import com.ogh.shared.domain.StreamState
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.VideoSource
import com.ogh.shared.media.MediaPermissionState
import com.ogh.shared.media.UnsupportedMediaBackend
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class OghNavigatorAndMediaTest {

    @Test
    fun freshInstall_routesPreviewToSettingsUntilDestinationExists() {
        val initial = OghNavigationState(currentScreen = Screen.PREVIEW)
        val synced = initial.syncWithDestinations(hasDestinations = false, settingsLoaded = true)
        assertEquals(Screen.SETTINGS, synced.currentScreen)
        assertFalse(synced.isBackEnabled(hasDestinations = false))
    }

    @Test
    fun selectTab_blocksStreamTabWithoutDestinationsAndLocksDuringBroadcast() {
        val onSettings = OghNavigationState(currentScreen = Screen.SETTINGS)
        assertEquals(
            Screen.SETTINGS,
            onSettings.selectTab(NavTab.STREAM, StreamState.IDLE, hasDestinations = false).currentScreen,
        )
        assertEquals(
            Screen.PREVIEW,
            onSettings.selectTab(NavTab.STREAM, StreamState.IDLE, hasDestinations = true).currentScreen,
        )
        assertEquals(
            Screen.SETTINGS,
            onSettings.selectTab(NavTab.SETTINGS, StreamState.STREAMING, hasDestinations = true).currentScreen,
        )
    }

    @Test
    fun aboutBack_returnsToPreviousRootScreenWhenDestinationsExist() {
        val state = OghNavigationState(currentScreen = Screen.PREVIEW)
            .selectTab(NavTab.ABOUT, StreamState.IDLE, hasDestinations = true)
        assertEquals(Screen.ABOUT, state.currentScreen)
        assertEquals(Screen.PREVIEW, state.navigateBack(hasDestinations = true).currentScreen)
    }

    @Test
    fun desktopFoundationCapabilities_andUnsupportedBackendFailClosed() = runTest {
        val caps = PlatformCapabilities.desktopFoundation()
        assertFalse(caps.screenCaptureAvailable)
        assertFalse(caps.hasCamera)
        assertFalse(caps.supportsLiveStreaming)
        assertFalse(caps.supportsSecureCredentialPersistence)
        assertTrue(caps.supportedProviders.isEmpty())

        val backend = UnsupportedMediaBackend(caps)
        val perm = backend.checkCapturePermissions(VideoSource.SCREEN, AudioSettings())
        assertTrue(perm is MediaPermissionState.Unsupported)
        val result = backend.startSession(
            endpoints = listOf("rtmp://127.0.0.1/live/key"),
            videoSettings = VideoSettings(),
            audioSettings = AudioSettings(),
        )
        assertTrue(result.isFailure)
    }
}
