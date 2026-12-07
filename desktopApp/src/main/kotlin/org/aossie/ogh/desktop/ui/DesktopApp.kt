package org.aossie.ogh.desktop.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.ogh.shared.domain.VideoSource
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
import java.awt.FileDialog
import java.awt.Frame
import java.io.FilenameFilter
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import org.aossie.ogh.desktop.app.DesktopAppController

@Composable
fun DesktopApp(
    controller: DesktopAppController,
    parentWindow: Frame? = null,
) {
    val streamState by controller.streamState.collectAsState()
    val statusMessage by controller.statusMessage.collectAsState()
    val streamingStats by controller.streamingStats.collectAsState()
    val isSourceSwitching by controller.isSourceSwitching.collectAsState()
    val destinations by controller.destinationRepository.destinations.collectAsState()
    val videoSettings by controller.videoSettings.collectAsState()
    val audioSettings by controller.audioSettings.collectAsState()
    val streamMetadata by controller.streamMetadata.collectAsState()
    val connectedAccounts by controller.connectedAccounts.collectAsState()
    val currentScreen by controller.currentScreen.collectAsState()
    val editDestinationId by controller.editDestinationId.collectAsState()
    val bannerMessage by controller.bannerMessage.collectAsState()
    val capabilities by controller.capabilitiesFlow.collectAsState()
    var fileDialogOpen by remember { mutableStateOf(false) }

    LaunchedEffect(destinations.isEmpty(), streamState) {
        when {
            streamState.locksConfiguration -> controller.navigateTo(Screen.PREVIEW)
            destinations.isEmpty() && currentScreen == Screen.PREVIEW -> {
                controller.navigateTo(Screen.SETTINGS)
            }
        }
    }

    OghTheme {
        val showNavigationBar = !streamState.locksConfiguration && currentScreen in setOf(
            Screen.PREVIEW,
            Screen.SETTINGS,
            Screen.ABOUT,
        )

        Scaffold(
            bottomBar = {
                if (showNavigationBar) {
                    OghNavigationBar(
                        currentScreen = currentScreen,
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
                bannerMessage?.let { message ->
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        shape = RoundedCornerShape(8.dp),
                        color = OghColors.SurfaceContainerHighest,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = message,
                                style = MaterialTheme.typography.bodySmall,
                                color = OghColors.OnSurface,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = controller::dismissBanner) {
                                Text("Dismiss")
                            }
                        }
                    }
                }

                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    when (currentScreen) {
                    Screen.PREVIEW -> PreviewScreen(
                        state = PreviewUiState(
                            streamState = streamState,
                            statusMessage = statusMessage,
                            stats = streamingStats,
                            destinations = destinations,
                            videoSettings = videoSettings,
                            audioSettings = audioSettings,
                            availableVideoSources = capabilities.supportedVideoSources.toList(),
                            isSourceSwitching = isSourceSwitching,
                            canCaptureScreen = capabilities.supportsVideoSource(VideoSource.SCREEN),
                            canCaptureMicrophone = capabilities.supportsMicrophone,
                            canCaptureSystemAudio = capabilities.supportsSystemAudio,
                            canGoLive = capabilities.canStartStream,
                            capabilityNotice = capabilities.unavailableCaptureReason,
                        ),
                        previewContent = { modifier ->
                            controller.mediaBackend.PreviewSurface(
                                videoSettings = videoSettings,
                                streamState = streamState,
                                modifier = modifier,
                            )
                        },
                        onSelectScreen = { controller.selectVideoSource(VideoSource.SCREEN) },
                        onSelectCamera = controller::selectCameraOrFlip,
                        onToggleMicrophone = controller::toggleMicrophone,
                        onToggleSystemAudio = controller::toggleSystemAudio,
                        onStartStream = controller::startStream,
                        onStopStream = controller::stopStream,
                        onPauseVideo = controller::pauseVideo,
                        onResumeVideo = controller::resumeVideo,
                        onOpenDestinations = { controller.navigateTo(Screen.DESTINATIONS) },
                    )
                    Screen.DESTINATIONS -> DestinationsScreen(
                        destinations = destinations,
                        onToggleDestination = controller::toggleDestination,
                        onDeleteDestination = controller::removeDestination,
                        onBack = controller::navigateBack,
                        onAddDestination = { controller.navigateTo(Screen.ADD_DESTINATION) },
                        onEditDestination = { id -> controller.navigateTo(Screen.EDIT_DESTINATION, id) },
                    )
                    Screen.ADD_DESTINATION -> DestinationFormScreen(
                        onSubmit = { _, name, url, key, colorHex ->
                            controller.addDestination(name, url, key, colorHex)
                        },
                        onBack = controller::navigateBack,
                    )
                    Screen.EDIT_DESTINATION -> DestinationFormScreen(
                        existing = editDestinationId?.let(controller.destinationRepository::getById),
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
                        onChoosePauseImage = {
                            if (!fileDialogOpen) {
                                fileDialogOpen = true
                                try {
                                    chooseLocalImage(parentWindow, controller::showBanner)
                                        ?.let(controller::setPauseImagePath)
                                } finally {
                                    fileDialogOpen = false
                                }
                            }
                        },
                        onUseDefaultPauseImage = { controller.setPauseImagePath(null) },
                        onNavigateDestinations = { controller.navigateTo(Screen.DESTINATIONS) },
                        onAddDestination = { controller.navigateTo(Screen.ADD_DESTINATION) },
                        onNavigateAccounts = { controller.navigateTo(Screen.ACCOUNTS) },
                        onConnectProvider = controller::connectProvider,
                        capabilities = capabilities,
                    )
                    Screen.ACCOUNTS -> AccountsScreen(
                        connectedAccounts = connectedAccounts,
                        onConnect = controller::connectProvider,
                        onDisconnect = controller::disconnectProvider,
                        onBack = controller::navigateBack,
                        providerCapability = capabilities::providerCapability,
                    )
                    Screen.ABOUT -> DesktopAboutScreen(
                        onBack = controller::navigateBack,
                    )
                    }
                }
            }
        }
    }
}

@Composable
private fun DesktopAboutScreen(onBack: () -> Unit) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "←",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onBack() }
                        .wrapContentSize(Alignment.Center),
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    text = "About",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp),
        ) {
            Text(
                text = "Ogh",
                style = MaterialTheme.typography.headlineLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

private fun chooseLocalImage(parentWindow: Frame?, onError: (String) -> Unit): String? {
    val dialog = FileDialog(parentWindow, "Select Pause Image", FileDialog.LOAD).apply {
        filenameFilter = FilenameFilter { _, name ->
            val lower = name.lowercase(Locale.US)
            lower.endsWith(".png") || lower.endsWith(".jpg") ||
                lower.endsWith(".jpeg") || lower.endsWith(".webp")
        }
        isVisible = true
    }
    val directory = dialog.directory ?: return null
    val file = dialog.file ?: return null
    val selected = Path.of(directory, file)
    if (!Files.isRegularFile(selected) || !Files.isReadable(selected)) {
        onError("Selected image file is not readable")
        return null
    }
    return selected.toString()
}
