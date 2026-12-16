package org.aossie.ogh.desktop

import com.ogh.shared.data.AppSettingsStore
import com.ogh.shared.domain.AppSettings
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.PlatformCapabilities
import com.ogh.shared.domain.Resolution
import com.ogh.shared.domain.StreamMetadata
import com.ogh.shared.domain.StreamState
import com.ogh.shared.domain.StreamingProvider
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import com.ogh.shared.media.MediaBackendListener
import com.ogh.shared.media.MediaPermissionState
import com.ogh.shared.media.PlatformMediaBackend
import com.ogh.shared.ui.navigation.NavTab
import com.ogh.shared.ui.navigation.Screen
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

@OptIn(ExperimentalCoroutinesApi::class)
class DesktopAppControllerTest {

    @Test
    fun unsupportedDesktopFoundation_gatesCaptureAndNeverLocksBroadcastState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val settingsStore = InMemorySettingsStore()
            val destinationStore = DesktopDestinationStore()
            val controller = DesktopAppController(
                settingsStore = settingsStore,
                destinationStore = destinationStore,
                mainDispatcher = dispatcher,
            )

            controller.initialize()
            assertEquals(Screen.SETTINGS, controller.navState.value.currentScreen)
            assertFalse(destinationStore.persistsAcrossRestarts)
            assertFalse(controller.capabilities.value.supportsLiveStreaming)

            assertNull(
                controller.addDestination(
                    name = "Local RTMP",
                    url = "rtmp://127.0.0.1/live",
                    key = "secret",
                ),
            )
            controller.selectTab(NavTab.STREAM)
            assertEquals(Screen.PREVIEW, controller.navState.value.currentScreen)

            controller.selectScreenSource()
            controller.selectCameraSource()
            controller.toggleMicrophone()
            controller.toggleSystemAudio()
            assertEquals(VideoSource.SCREEN, controller.videoSettings.value.source)

            assertNotNull(controller.validateForStreaming())
            controller.startStream()
            advanceUntilIdle()
            assertEquals(StreamState.IDLE, controller.streamState.value)
            assertFalse(controller.streamState.value.locksConfiguration)

            controller.updateVideoSettings(
                controller.videoSettings.value.copy(resolution = Resolution.FHD_1080),
            )
            controller.shutdown()
            assertEquals(Resolution.FHD_1080, settingsStore.saved.videoSettings.resolution)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun capableMediaBackend_enforcesPermissionsAndSessionLifecycle() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val backend = FakeDesktopMediaBackend(
                permissionState = MediaPermissionState.Denied("Screen permission denied"),
            )
            val controller = DesktopAppController(
                settingsStore = InMemorySettingsStore(),
                destinationStore = DesktopDestinationStore(),
                mediaBackend = backend,
                mainDispatcher = dispatcher,
            )

            controller.initialize()
            assertNull(controller.addDestination("Ingest", "rtmps://ingest.example/live", "abc"))
            controller.startStream()
            advanceUntilIdle()
            assertEquals(StreamState.ERROR, controller.streamState.value)
            assertEquals("Screen permission denied", controller.statusMessage.value)

            backend.permissionState = MediaPermissionState.Granted
            controller.startStream()
            advanceUntilIdle()
            assertEquals(StreamState.STREAMING, controller.streamState.value)
            assertTrue(controller.streamState.value.locksConfiguration)
            assertEquals(listOf("rtmps://ingest.example/live/abc"), backend.startedEndpoints)

            controller.pauseVideo()
            advanceUntilIdle()
            assertEquals(StreamState.PAUSED, controller.streamState.value)

            controller.resumeVideo()
            advanceUntilIdle()
            assertEquals(StreamState.STREAMING, controller.streamState.value)

            controller.selectCameraSource()
            advanceUntilIdle()
            assertEquals(VideoSource.BACK_CAMERA, controller.videoSettings.value.source)

            controller.shutdown()
            assertTrue(backend.stopped)
            assertTrue(backend.closed)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun earlyMutationsAndShutdownBeforeLoad_doNotOverwritePersistedSettings() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val persisted = AppSettings(
                videoSettings = VideoSettings(resolution = Resolution.UHD_2160, fps = 60),
                streamMetadata = StreamMetadata(title = "Saved Title"),
            )
            val store = InMemorySettingsStore(saved = persisted)
            val controller = DesktopAppController(
                settingsStore = store,
                destinationStore = DesktopDestinationStore(),
                mainDispatcher = dispatcher,
            )

            assertFalse(controller.settingsLoaded.value)
            assertNotNull(controller.addDestination("Early", "rtmp://127.0.0.1/live", "key"))
            controller.updateVideoSettings(VideoSettings(resolution = Resolution.LOW_360))
            controller.updateStreamMetadata(StreamMetadata(title = "Overwritten"))
            assertEquals(VideoSettings(), controller.videoSettings.value)
            assertEquals(StreamMetadata(), controller.streamMetadata.value)

            controller.shutdown()
            assertEquals(persisted, store.saved)
            assertEquals(0, store.saveCount)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun shutdown_whenSaveFails_stillReleasesBackendResources() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val backend = FakeDesktopMediaBackend(MediaPermissionState.Granted)
            val failingStore = object : AppSettingsStore {
                override suspend fun load(): AppSettings = AppSettings()
                override suspend fun save(settings: AppSettings) {
                    throw IOException("Read-only config directory")
                }
            }
            val controller = DesktopAppController(
                settingsStore = failingStore,
                destinationStore = DesktopDestinationStore(),
                mediaBackend = backend,
                mainDispatcher = dispatcher,
            )

            controller.initialize()
            assertNull(controller.addDestination("Ingest", "rtmps://ingest.example/live", "abc"))
            controller.startStream()
            advanceUntilIdle()
            assertEquals(StreamState.STREAMING, controller.streamState.value)

            controller.shutdown()
            assertTrue(backend.stopped)
            assertTrue(backend.closed)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun unreadableSettingsOnLoad_doNotOverwriteOnEditOrShutdown() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            var saveAttempts = 0
            val unreadableStore = object : AppSettingsStore {
                override suspend fun load(): AppSettings {
                    throw IOException("Permission denied")
                }

                override suspend fun save(settings: AppSettings) {
                    saveAttempts++
                }
            }
            val controller = DesktopAppController(
                settingsStore = unreadableStore,
                destinationStore = DesktopDestinationStore(),
                mainDispatcher = dispatcher,
            )

            controller.initialize()
            assertTrue(controller.settingsLoaded.value)
            assertNotNull(controller.settingsWarning.value)

            controller.updateVideoSettings(VideoSettings(resolution = Resolution.UHD_2160))
            advanceUntilIdle()
            controller.shutdown()

            assertEquals(0, saveAttempts)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun failedSave_surfacesWarningUntilLaterSaveSucceeds() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            var shouldFail = true
            val store = object : AppSettingsStore {
                override suspend fun load(): AppSettings = AppSettings()
                override suspend fun save(settings: AppSettings) {
                    if (shouldFail) throw IOException("Read-only directory")
                }
            }
            val controller = DesktopAppController(
                settingsStore = store,
                destinationStore = DesktopDestinationStore(),
                mainDispatcher = dispatcher,
            )

            controller.initialize()
            controller.updateVideoSettings(VideoSettings(resolution = Resolution.FHD_1080))
            advanceUntilIdle()
            assertNotNull(controller.settingsWarning.value)

            shouldFail = false
            controller.updateVideoSettings(VideoSettings(resolution = Resolution.HD_720))
            advanceUntilIdle()
            assertEquals(null, controller.settingsWarning.value)

            controller.shutdown()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun openableWebUrl_acceptsOnlyHttpAndHttpsWithHost() {
        assertTrue(isOpenableWebUrl("https://github.com/AOSSIE-Org/Ogh"))
        assertTrue(isOpenableWebUrl("https://github.com/AOSSIE-Org/Ogh/issues"))
        assertFalse(isOpenableWebUrl(""))
        assertFalse(isOpenableWebUrl("ssh://git@github.com/AOSSIE-Org/Ogh.git"))
        assertFalse(isOpenableWebUrl("file:///etc/passwd"))
        assertFalse(isOpenableWebUrl("javascript:alert(1)"))
    }

    private class InMemorySettingsStore(
        var saved: AppSettings = AppSettings(),
    ) : AppSettingsStore {
        var saveCount: Int = 0
        override suspend fun load(): AppSettings = saved
        override suspend fun save(settings: AppSettings) {
            saveCount++
            saved = settings
        }
    }

    private class FakeDesktopMediaBackend(
        var permissionState: MediaPermissionState,
    ) : PlatformMediaBackend {
        private val _capabilities = MutableStateFlow(
            PlatformCapabilities(
                screenCaptureAvailable = true,
                availableVideoSources = listOf(VideoSource.SCREEN, VideoSource.BACK_CAMERA),
                microphoneAvailable = true,
                systemAudioAvailable = true,
                supportsLiveStreaming = true,
                supportsOrientationLock = false,
                supportsKeepScreenAwake = false,
                supportsPauseImagePicker = false,
                supportsSecureCredentialPersistence = false,
                supportedProviders = emptySet<StreamingProvider>(),
            ),
        )
        override val capabilities: StateFlow<PlatformCapabilities> = _capabilities.asStateFlow()
        var startedEndpoints: List<String> = emptyList()
        var stopped = false
        var closed = false

        override fun setListener(listener: MediaBackendListener?) = Unit

        override suspend fun checkCapturePermissions(
            videoSource: VideoSource,
            audioSettings: AudioSettings,
        ): MediaPermissionState = permissionState

        override suspend fun startSession(
            endpoints: List<String>,
            videoSettings: VideoSettings,
            audioSettings: AudioSettings,
        ): Result<Unit> {
            startedEndpoints = endpoints
            return Result.success(Unit)
        }

        override suspend fun stopSession() {
            stopped = true
        }

        override suspend fun setVideoHidden(hidden: Boolean): Boolean = true

        override suspend fun switchVideoSource(source: VideoSource): Boolean = true

        override suspend fun updateLiveAudio(audioSettings: AudioSettings): Boolean = true

        override fun close() {
            closed = true
        }
    }
}
