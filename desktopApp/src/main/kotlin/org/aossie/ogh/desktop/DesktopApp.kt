package org.aossie.ogh.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.ogh.shared.domain.PlatformCapabilities
import com.ogh.shared.ui.AboutScreen
import com.ogh.shared.ui.AboutUiState
import com.ogh.shared.ui.AccountsScreen
import com.ogh.shared.ui.DestinationFormScreen
import com.ogh.shared.ui.DestinationsScreen
import com.ogh.shared.ui.PreviewScreen
import com.ogh.shared.ui.PreviewUiState
import com.ogh.shared.ui.SettingsScreen
import com.ogh.shared.ui.navigation.OghNavigationBar
import com.ogh.shared.ui.navigation.Screen
import com.ogh.shared.ui.theme.OghColors
import com.ogh.shared.ui.theme.OghTheme
import java.awt.Desktop
import java.io.File
import java.net.URI

/** Shared Compose Desktop root UI wired to [DesktopAppController]. */
@Composable
fun DesktopApp(
    controller: DesktopAppController,
    buildInfo: DesktopBuildInfo,
    onOpenUrl: (String) -> Unit = ::openDesktopUrl,
) {
    val streamState by controller.streamState.collectAsState()
    val statusMessage by controller.statusMessage.collectAsState()
    val streamingStats by controller.streamingStats.collectAsState()
    val isSourceSwitching by controller.isSourceSwitching.collectAsState()
    val destinations by controller.destinationRepository.destinations.collectAsState()
    val videoSettings by controller.videoSettings.collectAsState()
    val audioSettings by controller.audioSettings.collectAsState()
    val streamMetadata by controller.streamMetadata.collectAsState()
    val capabilities by controller.capabilities.collectAsState()
    val settingsLoaded by controller.settingsLoaded.collectAsState()
    val settingsWarning by controller.settingsWarning.collectAsState()
    val navState by controller.navState.collectAsState()

    OghTheme {
        if (!settingsLoaded) {
            Scaffold { innerPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
            }
            return@OghTheme
        }
        val showNavigationBar = !streamState.locksConfiguration && navState.showNavigationBar
        Scaffold(
            bottomBar = {
                if (showNavigationBar) {
                    OghNavigationBar(
                        currentScreen = navState.currentScreen,
                        canNavigateToStream = destinations.isNotEmpty(),
                        onTabSelected = controller::selectTab,
                    )
                }
            },
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                settingsWarning?.let { warning ->
                    Surface(
                        color = OghColors.SurfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = warning,
                            color = OghColors.Warning,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                }
                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    when (navState.currentScreen) {
                    Screen.PREVIEW -> PreviewScreen(
                        state = PreviewUiState(
                            streamState = streamState,
                            statusMessage = statusMessage,
                            stats = streamingStats,
                            destinations = destinations,
                            videoSettings = videoSettings,
                            audioSettings = audioSettings,
                            availableVideoSources = capabilities.availableVideoSources,
                            isSourceSwitching = isSourceSwitching,
                            capabilities = capabilities,
                        ),
                        previewContent = { modifier ->
                            DesktopPreviewPlaceholder(
                                capabilities = capabilities,
                                modifier = modifier,
                            )
                        },
                        onSelectScreen = controller::selectScreenSource,
                        onSelectCamera = controller::selectCameraSource,
                        onToggleMicrophone = controller::toggleMicrophone,
                        onToggleSystemAudio = controller::toggleSystemAudio,
                        onStartStream = controller::startStream,
                        onStopStream = controller::stopStream,
                        onPauseVideo = controller::pauseVideo,
                        onResumeVideo = controller::resumeVideo,
                        onOpenDestinations = {
                            controller.navigateToConfiguration(Screen.DESTINATIONS)
                        },
                    )
                    Screen.DESTINATIONS -> DestinationsScreen(
                        destinations = destinations,
                        onToggleDestination = controller::toggleDestination,
                        onDeleteDestination = controller::removeDestination,
                        onBack = controller::navigateBack,
                        onAddDestination = {
                            controller.navigateToConfiguration(Screen.ADD_DESTINATION)
                        },
                        onEditDestination = controller::openEditDestination,
                        storageNotice = if (capabilities.supportsSecureCredentialPersistence) {
                            null
                        } else {
                            "Manual RTMP stream keys stay in memory for this session only until secure desktop credential storage is added."
                        },
                    )
                    Screen.ADD_DESTINATION -> DestinationFormScreen(
                        onSubmit = { _, name, url, key, colorHex ->
                            controller.addDestination(name, url, key, colorHex)
                        },
                        onBack = controller::navigateBack,
                    )
                    Screen.EDIT_DESTINATION -> DestinationFormScreen(
                        existing = navState.editDestinationId?.let(controller.destinationRepository::getById),
                        onSubmit = { existing, name, url, key, colorHex ->
                            if (existing == null) {
                                "Destination not found"
                            } else {
                                controller.updateDestination(existing.id, name, url, key, colorHex)
                            }
                        },
                        onBack = controller::navigateBack,
                    )
                    Screen.SETTINGS -> SettingsScreen(
                        videoSettings = videoSettings,
                        metadata = streamMetadata,
                        destinations = destinations,
                        onVideoSettingsChanged = controller::updateVideoSettings,
                        onMetadataChanged = controller::updateStreamMetadata,
                        onChoosePauseImage = {},
                        onUseDefaultPauseImage = controller::clearPauseImage,
                        onNavigateDestinations = {
                            controller.navigateToConfiguration(Screen.DESTINATIONS)
                        },
                        onAddDestination = {
                            controller.navigateToConfiguration(Screen.ADD_DESTINATION)
                        },
                        onNavigateAccounts = {
                            controller.navigateToConfiguration(Screen.ACCOUNTS)
                        },
                        onConnectProvider = {},
                        capabilities = capabilities,
                    )
                    Screen.ACCOUNTS -> AccountsScreen(
                        connectedAccounts = emptyMap(),
                        onConnect = {},
                        onDisconnect = {},
                        onBack = controller::navigateBack,
                        supportedProviders = capabilities.supportedProviders,
                    )
                    Screen.ABOUT -> AboutScreen(
                        state = AboutUiState(
                            versionName = buildInfo.versionName,
                            buildType = "Desktop JVM",
                            platform = buildInfo.osDisplayName,
                            minimumPlatform = "Java 17 (Desktop)",
                            repositoryUrl = buildInfo.repositoryUrl.takeIf(::isOpenableWebUrl).orEmpty(),
                            tagline = "Open-source local-first live streaming",
                            privacySummary =
                                "Ogh desktop stores non-secret preferences locally. Manual RTMP stream keys are kept in memory for the current session only until OS-backed secure storage is configured. Ogh operates no analytics, advertising, account, or media-relay service.",
                        ),
                        onOpenUrl = onOpenUrl,
                        onBack = controller::navigateBack,
                    )
                }
                }
            }
        }
    }
}

@Composable
private fun DesktopPreviewPlaceholder(
    capabilities: PlatformCapabilities,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        if (!capabilities.supportsLiveStreaming) {
            Text(
                text = "No native capture source active",
                color = OghColors.OnSurfaceMuted,
            )
        }
    }
}

internal fun isOpenableWebUrl(url: String): Boolean = runCatching {
    val uri = URI(url.trim())
    val scheme = uri.scheme?.lowercase()
    (scheme == "https" || scheme == "http") && !uri.host.isNullOrBlank()
}.getOrDefault(false)

internal fun openDesktopUrl(url: String) {
    val trimmed = url.trim()
    if (!isOpenableWebUrl(trimmed)) return
    val uri = URI(trimmed)

    val openedViaAwt = runCatching {
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
            Desktop.getDesktop().browse(uri)
            true
        } else {
            false
        }
    }.getOrDefault(false)
    if (openedViaAwt) return

    val os = System.getProperty("os.name").orEmpty().lowercase()
    runCatching {
        when {
            os.contains("win") -> ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", trimmed).start()
            File("/mnt/c/Windows/System32/rundll32.exe").exists() &&
                !System.getenv("WSL_DISTRO_NAME").isNullOrBlank() ->
                ProcessBuilder("/mnt/c/Windows/System32/rundll32.exe", "url.dll,FileProtocolHandler", trimmed).start()
            else -> ProcessBuilder("xdg-open", trimmed).start()
        }
    }
}
