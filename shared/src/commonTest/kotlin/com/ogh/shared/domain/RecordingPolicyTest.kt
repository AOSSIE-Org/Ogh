package com.ogh.shared.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecordingPolicyTest {

    @Test
    fun recordingState_isActiveOnlyWhilePreparingStartingRecordingOrSaving() {
        assertFalse(RecordingState.IDLE.isActive)
        assertTrue(RecordingState.PREPARING.isActive)
        assertTrue(RecordingState.STARTING.isActive)
        assertTrue(RecordingState.RECORDING.isActive)
        assertTrue(RecordingState.SAVING.isActive)
        assertFalse(RecordingState.STOPPED.isActive)
        assertFalse(RecordingState.ERROR.isActive)
    }

    @Test
    fun freeSpaceChecks_enforceStartAndActiveThresholds() {
        assertFalse(RecordingPolicy.hasSufficientSpaceForStart(RecordingPolicy.MIN_START_FREE_BYTES - 1))
        assertTrue(RecordingPolicy.hasSufficientSpaceForStart(RecordingPolicy.MIN_START_FREE_BYTES))
        assertFalse(RecordingPolicy.hasSufficientSpaceWhileRecording(RecordingPolicy.MIN_ACTIVE_FREE_BYTES - 1))
        assertTrue(RecordingPolicy.hasSufficientSpaceWhileRecording(RecordingPolicy.MIN_ACTIVE_FREE_BYTES))

        assertTrue(RecordingPolicy.hasSufficientSpaceForStart(StorageCheck.Unmeasured))
        assertTrue(RecordingPolicy.hasSufficientSpaceWhileRecording(StorageCheck.Unmeasured))
        assertFalse(
            RecordingPolicy.hasSufficientSpaceForStart(
                StorageCheck.Available(RecordingPolicy.MIN_START_FREE_BYTES - 1),
            ),
        )
        assertFalse(
            RecordingPolicy.hasSufficientSpaceWhileRecording(
                StorageCheck.Available(RecordingPolicy.MIN_ACTIVE_FREE_BYTES - 1),
            ),
        )
    }

    @Test
    fun buildFileName_sanitizesTimestamp() {
        assertEquals("Ogh_20261210_180000.mp4", RecordingPolicy.buildFileName("20261210_180000"))
        assertEquals("Ogh_20261210_180000_2.mp4", RecordingPolicy.buildFileName("20261210_180000", attempt = 2))
        assertEquals("Ogh_2026_12_10.mp4", RecordingPolicy.buildFileName("2026:12/10"))
        assertEquals("Ogh_recording.mp4", RecordingPolicy.buildFileName("   "))
    }

    @Test
    fun locksConfiguration_isTrueWhenEitherStreamingOrRecordingIsActive() {
        assertFalse(RecordingPolicy.locksConfiguration(StreamState.IDLE, RecordingState.IDLE))
        assertFalse(RecordingPolicy.locksConfiguration(StreamState.STOPPED, RecordingState.ERROR))
        assertTrue(RecordingPolicy.locksConfiguration(StreamState.IDLE, RecordingState.PREPARING))
        assertTrue(RecordingPolicy.locksConfiguration(StreamState.IDLE, RecordingState.STARTING))
        assertTrue(RecordingPolicy.locksConfiguration(StreamState.IDLE, RecordingState.RECORDING))
        assertTrue(RecordingPolicy.locksConfiguration(StreamState.IDLE, RecordingState.SAVING))
        assertTrue(RecordingPolicy.locksConfiguration(StreamState.STREAMING, RecordingState.IDLE))
    }

    @Test
    fun shouldFinishSession_requiresBothOutputsInactive() {
        assertTrue(RecordingPolicy.shouldFinishSession(isStreaming = false, isRecording = false))
        assertFalse(RecordingPolicy.shouldFinishSession(isStreaming = true, isRecording = false))
        assertFalse(RecordingPolicy.shouldFinishSession(isStreaming = false, isRecording = true))
        assertFalse(RecordingPolicy.shouldFinishSession(isStreaming = true, isRecording = true))
    }

    @Test
    fun formatDuration_formatsMinutesAndHours() {
        assertEquals("00:00", StreamingStats.formatDuration(-5))
        assertEquals("01:05", StreamingStats.formatDuration(65))
        assertEquals("01:01:01", StreamingStats.formatDuration(3661))
    }
}
