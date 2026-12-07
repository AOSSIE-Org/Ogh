package org.aossie.ogh.desktop.permissions

import org.aossie.ogh.desktop.media.DesktopMediaBackend

enum class MediaPermission(val displayName: String) {
    SCREEN_CAPTURE("Screen Capture"),
    CAMERA("Camera"),
    MICROPHONE("Microphone"),
    SYSTEM_AUDIO("System Audio"),
}

enum class PermissionState {
    GRANTED,
    PROMPT_REQUIRED,
    DENIED,
    UNSUPPORTED,
}

data class PermissionCheckResult(
    val permission: MediaPermission,
    val state: PermissionState,
    val message: String? = null,
    val canOpenSystemSettings: Boolean = false,
) {
    val isGranted: Boolean
        get() = state == PermissionState.GRANTED
}

interface DesktopPermissionManager {
    fun checkPermission(permission: MediaPermission): PermissionCheckResult
    suspend fun requestPermission(permission: MediaPermission): PermissionCheckResult
    fun openPermissionSettings(permission: MediaPermission): Boolean
}

class BackendDesktopPermissionManager(
    private val backend: DesktopMediaBackend,
) : DesktopPermissionManager {
    override fun checkPermission(permission: MediaPermission): PermissionCheckResult =
        backend.checkPermission(permission)

    override suspend fun requestPermission(permission: MediaPermission): PermissionCheckResult =
        backend.requestPermission(permission)

    override fun openPermissionSettings(permission: MediaPermission): Boolean =
        backend.openPermissionSettings(permission)
}
