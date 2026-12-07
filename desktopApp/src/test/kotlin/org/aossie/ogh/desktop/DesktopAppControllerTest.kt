package org.aossie.ogh.desktop

import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import com.ogh.shared.data.AppSettingsStore
import com.ogh.shared.domain.AppSettings
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.Destination
import com.ogh.shared.domain.ProviderAccount
import com.ogh.shared.domain.ProviderCapability
import com.ogh.shared.domain.StreamMetadata
import com.ogh.shared.domain.StreamState
import com.ogh.shared.domain.StreamingProvider
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import com.ogh.shared.ui.navigation.NavTab
import com.ogh.shared.ui.navigation.Screen
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.aossie.ogh.desktop.app.DesktopAppController
import org.aossie.ogh.desktop.media.DesktopMediaBackend
import org.aossie.ogh.desktop.media.MediaBackendCallbacks
import org.aossie.ogh.desktop.media.MediaBackendCapabilities
import org.aossie.ogh.desktop.media.UnavailableDesktopMediaBackend
import org.aossie.ogh.desktop.oauth.DesktopProviderAuth
import org.aossie.ogh.desktop.oauth.FoundationDesktopProviderAuth
import org.aossie.ogh.desktop.permissions.MediaPermission
import org.aossie.ogh.desktop.permissions.PermissionCheckResult
import org.aossie.ogh.desktop.permissions.PermissionState
import org.aossie.ogh.desktop.security.DesktopDestinationStorage
import org.aossie.ogh.desktop.security.DesktopTokenStore
import org.aossie.ogh.desktop.ui.DesktopApp

@OptIn(ExperimentalCoroutinesApi::class)
class DesktopAppControllerTest {

    private lateinit var tempDir: Path

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("ogh-controller-test")
    }

    @AfterTest
    fun tearDown() {
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun unavailableBackend_exposesExplicitCapabilitiesAndRefusesGoLive() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val secrets = InMemorySecretStorage(isAvailable = true)
            val controller = DesktopAppController(
                settingsStore = InMemoryAppSettingsStore(),
                destinationStorage = DesktopDestinationStorage(secrets),
                tokenStore = DesktopTokenStore(secrets),
                mediaBackend = UnavailableDesktopMediaBackend("Linux"),
                providerAuth = FoundationDesktopProviderAuth(secureStorageAvailable = true),
                mainDispatcher = dispatcher,
                ioDispatcher = dispatcher,
                supportsFileChooser = false,
            )
            controller.start()
            advanceUntilIdle()

            assertEquals(Screen.SETTINGS, controller.currentScreen.value)
            assertFalse(controller.capabilities.canStartStream)
            assertFalse(controller.capabilities.supportsOrientationLock)
            assertFalse(controller.capabilities.supportsMicrophone)
            assertFalse(controller.capabilities.supportsSystemAudio)

            assertNull(controller.addDestination("Main", "rtmps://example.com/live", "secret", "#D946EF"))
            controller.startStream()
            advanceUntilIdle()

            assertEquals(StreamState.IDLE, controller.streamState.value)
            assertNotNull(controller.bannerMessage.value)

            controller.shutdown()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun attachedBackend_enforcesPermissionsAndRunsSessionLifecycle() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val secrets = InMemorySecretStorage(isAvailable = true)
            val destStorage = DesktopDestinationStorage(secrets)
            destStorage.save(listOf(Destination("d1", "Main", "rtmps://example.com/live", "secret")))
            val backend = FakeDesktopMediaBackend()
            val controller = DesktopAppController(
                settingsStore = InMemoryAppSettingsStore(),
                destinationStorage = destStorage,
                tokenStore = DesktopTokenStore(secrets),
                mediaBackend = backend,
                providerAuth = FakeProviderAuth(),
                mainDispatcher = dispatcher,
                ioDispatcher = dispatcher,
                supportsFileChooser = true,
                clockMs = { 1_000L },
            )
            controller.start()
            advanceUntilIdle()

            assertEquals(Screen.PREVIEW, controller.currentScreen.value)
            assertTrue(controller.capabilities.canStartStream)

            backend.permissionStates[MediaPermission.SCREEN_CAPTURE] = PermissionState.DENIED
            controller.startStream()
            advanceUntilIdle()
            assertEquals(StreamState.IDLE, controller.streamState.value)
            assertFalse(backend.startStreamingCalled)

            backend.permissionStates[MediaPermission.SCREEN_CAPTURE] = PermissionState.PROMPT_REQUIRED
            controller.startStream()
            advanceUntilIdle()
            assertTrue(backend.requestedPermissions.contains(MediaPermission.SCREEN_CAPTURE))
            assertTrue(backend.startStreamingCalled)
            assertEquals(listOf("rtmps://example.com/live/secret"), backend.lastEndpoints)
            assertEquals(StreamState.STREAMING, controller.streamState.value)

            controller.selectTab(NavTab.SETTINGS)
            assertEquals(Screen.PREVIEW, controller.currentScreen.value)

            controller.pauseVideo()
            advanceUntilIdle()
            assertEquals(StreamState.PAUSED, controller.streamState.value)

            controller.resumeVideo()
            advanceUntilIdle()
            assertEquals(StreamState.STREAMING, controller.streamState.value)

            controller.selectVideoSource(VideoSource.BACK_CAMERA)
            advanceUntilIdle()
            assertEquals(VideoSource.BACK_CAMERA, controller.videoSettings.value.source)

            controller.stopStream()
            advanceUntilIdle()
            assertEquals(StreamState.STOPPED, controller.streamState.value)
            assertTrue(backend.stopStreamingCalled)

            controller.shutdown()
            assertTrue(backend.released)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun headlessComposeUi_rendersAllDesktopScreensWithoutErrors() {
        val secrets = InMemorySecretStorage(isAvailable = true)
        val controller = DesktopAppController(
            settingsStore = InMemoryAppSettingsStore(),
            destinationStorage = DesktopDestinationStorage(secrets),
            tokenStore = DesktopTokenStore(secrets),
            mediaBackend = UnavailableDesktopMediaBackend("Linux"),
            providerAuth = FoundationDesktopProviderAuth(secureStorageAvailable = true),
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            supportsFileChooser = false,
        )
        controller.start()

        val scene = ImageComposeScene(width = 480, height = 820) {
            DesktopApp(controller)
        }
        try {
            scene.render()
            controller.navigateTo(Screen.ADD_DESTINATION)
            scene.render()
            controller.addDestination("Main", "rtmps://example.com/live", "key", "#D946EF")
            controller.navigateTo(Screen.DESTINATIONS)
            scene.render()
            controller.navigateTo(Screen.ACCOUNTS)
            scene.render()
            controller.navigateTo(Screen.ABOUT)
            scene.render()
            controller.navigateTo(Screen.PREVIEW)
            scene.render()
        } finally {
            scene.close()
            controller.shutdown()
        }
    }

    @Test
    fun stopDuringPreparing_doesNotStartMediaBackend() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val secrets = InMemorySecretStorage(isAvailable = true)
            val destStorage = DesktopDestinationStorage(secrets)
            destStorage.save(listOf(Destination("d1", "Main", "rtmps://example.com/live", "secret")))
            val backend = FakeDesktopMediaBackend()
            backend.permissionStates[MediaPermission.SCREEN_CAPTURE] = PermissionState.PROMPT_REQUIRED
            val controller = DesktopAppController(
                settingsStore = InMemoryAppSettingsStore(),
                destinationStorage = destStorage,
                tokenStore = DesktopTokenStore(secrets),
                mediaBackend = backend,
                providerAuth = FakeProviderAuth(),
                mainDispatcher = dispatcher,
                ioDispatcher = dispatcher,
            )
            controller.start()
            advanceUntilIdle()
            controller.startStream()
            assertEquals(StreamState.PREPARING, controller.streamState.value)

            controller.stopStream()
            advanceUntilIdle()

            assertEquals(StreamState.STOPPED, controller.streamState.value)
            assertFalse(backend.startStreamingCalled)
            controller.shutdown()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun cleanShutdown_doesNotRewriteUnchangedDestinations() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val secrets = InMemorySecretStorage(isAvailable = true)
            val destStorage = DesktopDestinationStorage(secrets)
            destStorage.save(listOf(Destination("d1", "Main", "rtmps://example.com/live", "secret")))
            secrets.writeCount = 0

            val controller = DesktopAppController(
                settingsStore = InMemoryAppSettingsStore(),
                destinationStorage = destStorage,
                tokenStore = DesktopTokenStore(secrets),
                mediaBackend = FakeDesktopMediaBackend(),
                providerAuth = FakeProviderAuth(),
                mainDispatcher = dispatcher,
                ioDispatcher = dispatcher,
            )
            controller.start()
            advanceUntilIdle()
            controller.shutdown()

            assertEquals(0, secrets.writeCount)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun rapidSelectVideoSource_ignoresOverlappingPermissionPrompts() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val secrets = InMemorySecretStorage(isAvailable = true)
            val backend = FakeDesktopMediaBackend()
            backend.permissionStates[MediaPermission.CAMERA] = PermissionState.PROMPT_REQUIRED
            backend.permissionDelayMs = 100L
            val controller = DesktopAppController(
                settingsStore = InMemoryAppSettingsStore(),
                destinationStorage = DesktopDestinationStorage(secrets),
                tokenStore = DesktopTokenStore(secrets),
                mediaBackend = backend,
                providerAuth = FakeProviderAuth(),
                mainDispatcher = dispatcher,
                ioDispatcher = dispatcher,
            )
            controller.start()
            advanceUntilIdle()

            controller.selectVideoSource(VideoSource.BACK_CAMERA)
            controller.selectVideoSource(VideoSource.BACK_CAMERA)
            advanceUntilIdle()

            assertEquals(1, backend.requestedPermissions.count { it == MediaPermission.CAMERA })
            controller.shutdown()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun rapidLiveToggleMicrophone_ignoresOverlappingPermissionPrompts() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val secrets = InMemorySecretStorage(isAvailable = true)
            val destStorage = DesktopDestinationStorage(secrets)
            destStorage.save(listOf(Destination("d1", "Main", "rtmps://example.com/live", "secret")))
            val backend = FakeDesktopMediaBackend()
            val controller = DesktopAppController(
                settingsStore = InMemoryAppSettingsStore(),
                destinationStorage = destStorage,
                tokenStore = DesktopTokenStore(secrets),
                mediaBackend = backend,
                providerAuth = FakeProviderAuth(),
                mainDispatcher = dispatcher,
                ioDispatcher = dispatcher,
            )
            controller.start()
            advanceUntilIdle()
            controller.startStream()
            advanceUntilIdle()
            assertEquals(StreamState.STREAMING, controller.streamState.value)

            controller.updateVideoSettings(controller.videoSettings.value)
            controller.toggleMicrophone()
            advanceUntilIdle()
            assertFalse(controller.audioSettings.value.enableMicrophone)

            backend.permissionStates[MediaPermission.MICROPHONE] = PermissionState.PROMPT_REQUIRED
            backend.permissionDelayMs = 100L
            controller.toggleMicrophone()
            controller.toggleMicrophone()
            advanceUntilIdle()

            assertEquals(1, backend.requestedPermissions.count { it == MediaPermission.MICROPHONE })
            assertTrue(controller.audioSettings.value.enableMicrophone)
            controller.shutdown()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun shutdown_doesNotRewriteDestinationsAlreadySavedByBackgroundLoop() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val secrets = InMemorySecretStorage(isAvailable = true)
            val destStorage = DesktopDestinationStorage(secrets)
            val controller = DesktopAppController(
                settingsStore = InMemoryAppSettingsStore(),
                destinationStorage = destStorage,
                tokenStore = DesktopTokenStore(secrets),
                mediaBackend = FakeDesktopMediaBackend(),
                providerAuth = FakeProviderAuth(),
                mainDispatcher = dispatcher,
                ioDispatcher = dispatcher,
            )
            controller.start()
            advanceUntilIdle()

            controller.addDestination("Main", "rtmps://example.com/live", "secret", "#D946EF")
            advanceUntilIdle()
            assertEquals(1, secrets.writeCount)

            controller.shutdown()
            assertEquals(1, secrets.writeCount)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun transientKeyringReadError_surfacesBannerWithoutWipingSecrets() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val secrets = InMemorySecretStorage(isAvailable = true)
            val initialStorage = DesktopDestinationStorage(secrets)
            initialStorage.save(listOf(Destination("d1", "Main", "rtmps://example.com/live", "secret")))
            secrets.failNextReads = true

            val controller = DesktopAppController(
                settingsStore = InMemoryAppSettingsStore(),
                destinationStorage = DesktopDestinationStorage(secrets),
                tokenStore = DesktopTokenStore(secrets),
                mediaBackend = FakeDesktopMediaBackend(),
                providerAuth = FakeProviderAuth(),
                mainDispatcher = dispatcher,
                ioDispatcher = dispatcher,
            )
            controller.start()
            advanceUntilIdle()

            assertNotNull(controller.bannerMessage.value)
            assertTrue(secrets.entries.isNotEmpty())
            controller.shutdown()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun cliSmokeTest_completesCleanly() {
        runSmokeTest()
    }
}

private class InMemoryAppSettingsStore(
    var current: AppSettings = AppSettings(),
) : AppSettingsStore {
    override suspend fun load(): AppSettings = current
    override suspend fun save(settings: AppSettings) {
        current = settings
    }
}

private class FakeDesktopMediaBackend : DesktopMediaBackend {
    override val backendName: String = "FakeDesktopBackend"
    override val capabilities = MediaBackendCapabilities(
        supportedVideoSources = setOf(VideoSource.SCREEN, VideoSource.BACK_CAMERA),
        supportsMicrophone = true,
        supportsSystemAudio = true,
        supportsLiveVideoSourceSwitch = true,
        supportsLiveAudioToggle = true,
        supportsPauseSlate = true,
        supportsKeepScreenAwake = true,
    )

    val permissionStates = mutableMapOf(
        MediaPermission.SCREEN_CAPTURE to PermissionState.GRANTED,
        MediaPermission.CAMERA to PermissionState.GRANTED,
        MediaPermission.MICROPHONE to PermissionState.GRANTED,
        MediaPermission.SYSTEM_AUDIO to PermissionState.GRANTED,
    )
    val requestedPermissions = mutableListOf<MediaPermission>()
    var permissionDelayMs = 0L
    var startStreamingCalled = false
    var stopStreamingCalled = false
    var released = false
    var lastEndpoints: List<String> = emptyList()

    override fun checkPermission(permission: MediaPermission): PermissionCheckResult {
        val state = permissionStates[permission] ?: PermissionState.GRANTED
        return PermissionCheckResult(permission, state)
    }

    override suspend fun requestPermission(permission: MediaPermission): PermissionCheckResult {
        if (permissionDelayMs > 0) kotlinx.coroutines.delay(permissionDelayMs)
        requestedPermissions += permission
        val current = permissionStates[permission] ?: PermissionState.GRANTED
        val next = if (current == PermissionState.PROMPT_REQUIRED) PermissionState.GRANTED else current
        permissionStates[permission] = next
        return PermissionCheckResult(permission, next)
    }

    override suspend fun startPreview(source: VideoSource): Boolean = true
    override suspend fun stopPreview() = Unit

    override suspend fun startStreaming(
        endpoints: List<String>,
        videoSettings: VideoSettings,
        audioSettings: AudioSettings,
        callbacks: MediaBackendCallbacks,
    ): Boolean {
        startStreamingCalled = true
        lastEndpoints = endpoints
        callbacks.onConnectionStarted(endpoints.first())
        callbacks.onConnectionSuccess()
        return true
    }

    override suspend fun stopStreaming() {
        stopStreamingCalled = true
    }

    override suspend fun pauseVideo(): Boolean = true
    override suspend fun resumeVideo(): Boolean = true
    override suspend fun switchVideoSource(source: VideoSource): Boolean = true
    override suspend fun updateLiveAudio(enableMicrophone: Boolean, enableSystemAudio: Boolean): Boolean = true

    @Composable
    override fun PreviewSurface(videoSettings: VideoSettings, streamState: StreamState, modifier: Modifier) = Unit

    override fun release() {
        released = true
    }
}

private class FakeProviderAuth : DesktopProviderAuth {
    override fun capabilityFor(provider: StreamingProvider): ProviderCapability =
        ProviderCapability(supported = true)

    override suspend fun connect(provider: StreamingProvider, onStatus: (String) -> Unit): Result<ProviderAccount> =
        Result.failure(UnsupportedOperationException("Unused"))

    override suspend fun disconnect(provider: StreamingProvider, account: ProviderAccount): Result<Unit> =
        Result.success(Unit)

    override suspend fun resolveIngestEndpoint(
        provider: StreamingProvider,
        account: ProviderAccount,
        metadata: StreamMetadata,
    ): Result<String> = Result.success("rtmp://provider.example/live/key")
}
