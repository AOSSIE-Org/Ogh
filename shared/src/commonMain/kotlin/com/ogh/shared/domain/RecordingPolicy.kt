package com.ogh.shared.domain

enum class RecordingState {
    IDLE,
    PREPARING,
    RECORDING,
    STOPPED,
    ERROR,
    ;

    val isActive: Boolean
        get() = this == PREPARING || this == RECORDING
}

object RecordingPolicy {
    const val MIN_START_FREE_BYTES: Long = 50L * 1024L * 1024L
    const val MIN_ACTIVE_FREE_BYTES: Long = 20L * 1024L * 1024L

    fun hasSufficientSpaceForStart(availableBytes: Long): Boolean =
        availableBytes >= MIN_START_FREE_BYTES

    fun hasSufficientSpaceWhileRecording(availableBytes: Long): Boolean =
        availableBytes >= MIN_ACTIVE_FREE_BYTES

    fun buildFileName(timestamp: String): String {
        val sanitized = timestamp.trim().replace(Regex("[^A-Za-z0-9_-]"), "_")
        val suffix = sanitized.ifEmpty { "recording" }
        return "Ogh_$suffix.mp4"
    }

    fun locksConfiguration(streamState: StreamState, recordingState: RecordingState): Boolean =
        streamState.locksConfiguration || recordingState.isActive

    fun shouldFinishSession(isStreaming: Boolean, isRecording: Boolean): Boolean =
        !isStreaming && !isRecording
}
