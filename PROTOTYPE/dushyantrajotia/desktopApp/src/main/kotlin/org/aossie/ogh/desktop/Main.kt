package org.aossie.ogh.desktop

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.ogh.shared.domain.Resolution
import com.ogh.shared.media.PlatformMediaBackend
import com.ogh.shared.media.UnsupportedMediaBackend
import com.ogh.shared.ui.navigation.NavTab
import com.ogh.shared.ui.navigation.Screen
import java.awt.Dimension
import java.nio.file.Files
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.aossie.ogh.desktop.media.windows.WindowsMediaBackend

fun main(args: Array<String>) {
    if ("--smoke-test" in args) {
        runHeadlessSmokeTest()
        return
    }

    val controller = DesktopAppController(
        mediaBackend = createDesktopMediaBackend(),
    )
    val buildInfo = DesktopBuildInfo.load()

    application {
        val uiScope = rememberCoroutineScope()
        var isClosing by remember { mutableStateOf(false) }

        LaunchedEffect(controller) {
            controller.initialize()
        }

        Window(
            onCloseRequest = {
                if (!isClosing) {
                    isClosing = true
                    uiScope.launch {
                        controller.shutdown()
                        exitApplication()
                    }
                }
            },
            title = "Ogh",
            state = rememberWindowState(width = 1040.dp, height = 740.dp),
        ) {
            remember(window) {
                window.minimumSize = Dimension(420, 620)
                true
            }
            DesktopApp(
                controller = controller,
                buildInfo = buildInfo,
            )
        }
    }
}

/**
 * Verifies desktop startup, settings persistence, session-only destination behavior,
 * navigation gating, capability reporting, and clean shutdown without requiring a display.
 */
internal fun runHeadlessSmokeTest() = runBlocking {
    val tempDir = Files.createTempDirectory("ogh-desktop-smoke")
    try {
        val settingsFile = tempDir.resolve("app_settings.json")
        val controller = DesktopAppController(
            settingsStore = DesktopSettingsStore(settingsFile),
            destinationStore = DesktopDestinationStore(),
        )
        controller.initialize()

        check(controller.navState.value.currentScreen == Screen.SETTINGS) {
            "Expected fresh desktop launch to open Settings"
        }
        check(!controller.capabilities.value.supportsLiveStreaming) {
            "Expected desktop foundation to report live streaming unsupported"
        }

        controller.updateVideoSettings(
            controller.videoSettings.value.copy(resolution = Resolution.FHD_1080),
        )
        val addError = controller.addDestination(
            name = "Smoke Test",
            url = "rtmps://live.example.com/app",
            key = "smoke-key",
        )
        check(addError == null) { "Expected valid RTMP destination, got: $addError" }

        controller.selectTab(NavTab.STREAM)
        check(controller.navState.value.currentScreen == Screen.PREVIEW) {
            "Expected Stream tab to become reachable once a destination exists"
        }

        controller.startStream()
        check(controller.navState.value.currentScreen == Screen.PREVIEW)
        check(!controller.streamState.value.locksConfiguration) {
            "Unsupported desktop backend must not enter an active locked broadcast state"
        }

        controller.shutdown()

        val reloaded = DesktopSettingsStore(settingsFile).load()
        check(reloaded.videoSettings.resolution == Resolution.FHD_1080) {
            "Expected desktop settings to persist across shutdown"
        }
        check(Files.notExists(tempDir.resolve("destinations.json"))) {
            "Desktop foundation must not persist plaintext stream keys on disk"
        }
        println("Desktop smoke test passed")
    } finally {
        tempDir.toFile().deleteRecursively()
    }
}

private fun createDesktopMediaBackend(): PlatformMediaBackend {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return if (os.contains("win")) {
        WindowsMediaBackend()
    } else {
        UnsupportedMediaBackend()
    }
}
