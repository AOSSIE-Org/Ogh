package com.ogh.shared.domain

enum class RecordingState {
    IDLE,
    PREPARING,
    STARTING,
    RECORDING,
    SAVING,
    STOPPED,
    ERROR,
    ;

    val isActive: Boolean
        get() = this == PREPARING || this == STARTING || this == RECORDING || this == SAVING
}

sealed interface StorageCheck {
    data class Available(val bytes: Long) : StorageCheck
    data object Unmeasured : StorageCheck
}

object RecordingPolicy {
    const val MIN_START_FREE_BYTES: Long = 50L * 1024L * 1024L
    const val MIN_ACTIVE_FREE_BYTES: Long = 20L * 1024L * 1024L

    fun hasSufficientSpaceForStart(availableBytes: Long): Boolean =
        availableBytes >= MIN_START_FREE_BYTES

    fun hasSufficientSpaceWhileRecording(availableBytes: Long): Boolean =
        availableBytes >= MIN_ACTIVE_FREE_BYTES

    fun hasSufficientSpaceForStart(check: StorageCheck): Boolean = when (check) {
        is StorageCheck.Available -> hasSufficientSpaceForStart(check.bytes)
        StorageCheck.Unmeasured -> true
    }

    fun hasSufficientSpaceWhileRecording(check: StorageCheck): Boolean = when (check) {
        is StorageCheck.Available -> hasSufficientSpaceWhileRecording(check.bytes)
        StorageCheck.Unmeasured -> true
    }

    fun buildFileName(timestamp: String, attempt: Int = 0): String {
        val sanitized = timestamp.trim().replace(Regex("[^A-Za-z0-9_-]"), "_")
        val suffix = sanitized.ifEmpty { "recording" }
        val collisionSuffix = if (attempt > 0) "_$attempt" else ""
        return "Ogh_${suffix}${collisionSuffix}.mp4"
    }

    fun locksConfiguration(streamState: StreamState, recordingState: RecordingState): Boolean =
        streamState.locksConfiguration || recordingState.isActive

    fun shouldFinishSession(isStreaming: Boolean, isRecording: Boolean): Boolean =
        !isStreaming && !isRecording
}
