package org.aossie.ogh.desktop

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.ogh.shared.domain.Resolution
import com.ogh.shared.ui.navigation.Screen
import java.awt.Dimension
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.aossie.ogh.desktop.app.DesktopAppController
import org.aossie.ogh.desktop.data.DesktopSettingsStore
import org.aossie.ogh.desktop.media.DesktopMediaBackend
import org.aossie.ogh.desktop.media.UnavailableDesktopMediaBackend
import org.aossie.ogh.desktop.oauth.FoundationDesktopProviderAuth
import org.aossie.ogh.desktop.platform.DesktopPaths
import org.aossie.ogh.desktop.security.DesktopDestinationStorage
import org.aossie.ogh.desktop.security.DesktopTokenStore
import org.aossie.ogh.desktop.security.OsKeyringSecretStorage
import org.aossie.ogh.desktop.security.SecretStorage
import org.aossie.ogh.desktop.ui.DesktopApp

fun main(args: Array<String>) {
    if ("--smoke-test" in args) {
        runSmokeTest()
        return
    }

    val controller = createDesktopController()
    controller.start()

    application {
        val windowState = rememberWindowState(width = 480.dp, height = 820.dp)
        Window(
            onCloseRequest = {
                controller.shutdown()
                exitApplication()
            },
            state = windowState,
            title = "Ogh",
            onPreviewKeyEvent = { event ->
                if (event.type == KeyEventType.KeyUp && event.key == Key.Escape && controller.canNavigateBack()) {
                    controller.navigateBack()
                    true
                } else {
                    false
                }
            },
        ) {
            window.minimumSize = Dimension(420, 640)
            DesktopApp(controller, parentWindow = window)
        }
    }
}

internal fun createDesktopController(
    configDir: Path = DesktopPaths.configDirectory(),
    secretStorage: SecretStorage = OsKeyringSecretStorage(dpapiFile = DesktopPaths.dpapiSecretsFile(configDir)),
    mediaBackend: DesktopMediaBackend = UnavailableDesktopMediaBackend(),
    useSwingMainDispatcher: Boolean = true,
): DesktopAppController {
    val settingsStore = DesktopSettingsStore(DesktopPaths.settingsFile(configDir))
    val destinationStorage = DesktopDestinationStorage(secretStorage)
    val tokenStore = DesktopTokenStore(secretStorage)
    val providerAuth = FoundationDesktopProviderAuth(secretStorage.isAvailable)
    return DesktopAppController(
        settingsStore = settingsStore,
        destinationStorage = destinationStorage,
        tokenStore = tokenStore,
        mediaBackend = mediaBackend,
        providerAuth = providerAuth,
        mainDispatcher = if (useSwingMainDispatcher) Dispatchers.Main.immediate else Dispatchers.Unconfined,
    )
}

internal fun runSmokeTest() {
    val tempDir = Files.createTempDirectory("ogh-desktop-smoke")
    try {
        val unavailableSecrets = object : SecretStorage {
            override val isAvailable: Boolean = false
            override val backendDescription: String = "Smoke test disabled keyring"
            override fun write(name: String, value: String?) = error("Unavailable")
            override fun read(name: String): String? = null
            override fun remove(vararg names: String) = Unit
        }
        val controller = createDesktopController(
            configDir = tempDir,
            secretStorage = unavailableSecrets,
            useSwingMainDispatcher = false,
        )
        controller.start()
        runBlocking {
            withTimeout(5_000) {
                while (!controller.settingsLoaded.value) delay(10)
            }
        }
        check(controller.currentScreen.value == Screen.SETTINGS)
        check(!controller.capabilities.canStartStream)
        check(!controller.capabilities.supportsOrientationLock)
        check(!controller.capabilities.secureStorageAvailable)

        controller.updateVideoSettings(controller.videoSettings.value.copy(resolution = Resolution.FHD_1080))
        controller.navigateTo(Screen.ABOUT)
        check(controller.currentScreen.value == Screen.ABOUT)
        controller.navigateBack()
        check(controller.currentScreen.value == Screen.SETTINGS)

        controller.shutdown()

        val reloaded = runBlocking { DesktopSettingsStore(DesktopPaths.settingsFile(tempDir)).load() }
        check(reloaded.videoSettings.resolution == Resolution.FHD_1080)
        println("Ogh desktop smoke test passed (${BuildMetadata.VERSION_NAME})")
    } finally {
        tempDir.toFile().deleteRecursively()
    }
}
