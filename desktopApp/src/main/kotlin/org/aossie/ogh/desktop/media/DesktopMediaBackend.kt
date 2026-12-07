package org.aossie.ogh.desktop.media

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.StreamState
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import com.ogh.shared.ui.theme.OghColors
import org.aossie.ogh.desktop.permissions.MediaPermission
import org.aossie.ogh.desktop.permissions.PermissionCheckResult
import org.aossie.ogh.desktop.permissions.PermissionState

interface MediaBackendCallbacks {
    fun onConnectionStarted(url: String)
    fun onConnectionSuccess()
    fun onNewBitrate(bitrateBps: Long)
    fun onConnectionFailed(reason: String)
    fun onDisconnect()
    fun onAuthError()
    fun onAuthSuccess()
    fun onCaptureError(reason: String)
}

data class MediaBackendCapabilities(
    val supportedVideoSources: Set<VideoSource> = emptySet(),
    val supportsMicrophone: Boolean = false,
    val supportsSystemAudio: Boolean = false,
    val supportsLiveVideoSourceSwitch: Boolean = false,
    val supportsLiveAudioToggle: Boolean = false,
    val supportsPauseSlate: Boolean = false,
    val supportsKeepScreenAwake: Boolean = false,
    val unavailableReason: String? = null,
)

interface DesktopMediaBackend {
    val backendName: String
    val capabilities: MediaBackendCapabilities

    fun checkPermission(permission: MediaPermission): PermissionCheckResult
    suspend fun requestPermission(permission: MediaPermission): PermissionCheckResult
    fun openPermissionSettings(permission: MediaPermission): Boolean = false

    suspend fun startPreview(source: VideoSource): Boolean
    suspend fun stopPreview()

    suspend fun startStreaming(
        endpoints: List<String>,
        videoSettings: VideoSettings,
        audioSettings: AudioSettings,
        callbacks: MediaBackendCallbacks,
    ): Boolean

    suspend fun stopStreaming()
    suspend fun pauseVideo(): Boolean
    suspend fun resumeVideo(): Boolean
    suspend fun switchVideoSource(source: VideoSource): Boolean
    suspend fun updateLiveAudio(enableMicrophone: Boolean, enableSystemAudio: Boolean): Boolean

    @Composable
    fun PreviewSurface(
        videoSettings: VideoSettings,
        streamState: StreamState,
        modifier: Modifier,
    )

    fun release()
}

class UnavailableDesktopMediaBackend(
    private val osDisplayName: String = System.getProperty("os.name").orEmpty().ifBlank { "Desktop" },
) : DesktopMediaBackend {

    override val backendName: String = "$osDisplayName (capture backend not attached)"

    override val capabilities: MediaBackendCapabilities = MediaBackendCapabilities(
        unavailableReason = "Native capture backend is not attached on $osDisplayName yet. " +
            "Destinations, settings, and security are active; live capture requires the OS backend.",
    )

    override fun checkPermission(permission: MediaPermission): PermissionCheckResult =
        unavailablePermission(permission)

    override suspend fun requestPermission(permission: MediaPermission): PermissionCheckResult =
        unavailablePermission(permission)

    override suspend fun startPreview(source: VideoSource): Boolean = false

    override suspend fun stopPreview() = Unit

    override suspend fun startStreaming(
        endpoints: List<String>,
        videoSettings: VideoSettings,
        audioSettings: AudioSettings,
        callbacks: MediaBackendCallbacks,
    ): Boolean = false

    override suspend fun stopStreaming() = Unit

    override suspend fun pauseVideo(): Boolean = false

    override suspend fun resumeVideo(): Boolean = false

    override suspend fun switchVideoSource(source: VideoSource): Boolean = false

    override suspend fun updateLiveAudio(
        enableMicrophone: Boolean,
        enableSystemAudio: Boolean,
    ): Boolean = false

    @Composable
    override fun PreviewSurface(
        videoSettings: VideoSettings,
        streamState: StreamState,
        modifier: Modifier,
    ) {
        Box(
            modifier = modifier
                .background(Color.Black)
                .padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Desktop capture backend unavailable",
                    style = MaterialTheme.typography.titleMedium,
                    color = OghColors.OnSurface,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = capabilities.unavailableReason.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = OghColors.OnSurfaceMuted,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }

    override fun release() = Unit

    private fun unavailablePermission(permission: MediaPermission): PermissionCheckResult =
        PermissionCheckResult(
            permission = permission,
            state = PermissionState.UNSUPPORTED,
            message = "${permission.displayName} requires a native $osDisplayName capture backend.",
        )
}
