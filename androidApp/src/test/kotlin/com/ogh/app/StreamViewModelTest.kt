package org.aossie.ogh

import org.aossie.ogh.ScreenCaptureService
import org.aossie.ogh.data.AppSettingsStore
import org.aossie.ogh.viewmodel.StreamViewModel
import com.ogh.shared.domain.AppSettings
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.Destination
import com.ogh.shared.domain.LatencyMode
import com.ogh.shared.domain.PrivacyStatus
import com.ogh.shared.domain.RecordingState
import com.ogh.shared.domain.StreamMetadata
import com.ogh.shared.domain.StreamingProvider
import com.ogh.shared.domain.DestinationConnectionStatus
import com.ogh.shared.domain.DestinationType
import com.ogh.shared.domain.StreamState
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFalse

class StreamViewModelTest {

    @Test
    fun initialState_isIdle() {
        val vm = StreamViewModel()
        assertEquals(StreamState.IDLE, vm.streamState.value)
    }

    @Test
    fun initialStatusMessage_isReady() {
        val vm = StreamViewModel()
        assertEquals("Ready to stream", vm.statusMessage.value)
    }

    @Test
    fun initialDestinations_isEmpty() {
        val vm = StreamViewModel()
        assertTrue(vm.destinationRepository.destinations.value.isEmpty())
    }

    // --- Destination Management ---

    @Test
    fun addDestination_validInputs_succeeds() {
        val vm = StreamViewModel()
        val error = vm.addDestination("YouTube", "rtmp://a.rtmp.youtube.com/live2", "test-key")
        assertNull(error)
        assertEquals(1, vm.destinationRepository.count())
    }

    @Test
    fun addDestination_invalidUrl_returnsError() {
        val vm = StreamViewModel()
        val error = vm.addDestination("YouTube", "http://invalid", "test-key")
        assertNotNull(error)
        assertEquals(0, vm.destinationRepository.count())
    }

    @Test
    fun addDestination_emptyName_returnsError() {
        val vm = StreamViewModel()
        val error = vm.addDestination("", "rtmp://test.com/live", "test-key")
        assertNotNull(error)
    }

    @Test
    fun addDestination_emptyKey_returnsError() {
        val vm = StreamViewModel()
        val error = vm.addDestination("Test", "rtmp://test.com/live", "")
        assertNotNull(error)
    }

    @Test
    fun removeDestination_removesCorrectly() {
        val vm = StreamViewModel()
        vm.addDestination("YouTube", "rtmp://a.rtmp.youtube.com/live2", "key1")
        vm.addDestination("Twitch", "rtmp://live.twitch.tv/app", "key2")
        assertEquals(2, vm.destinationRepository.count())

        val firstId = vm.destinationRepository.destinations.value.first().id
        vm.removeDestination(firstId)
        assertEquals(1, vm.destinationRepository.count())
    }

    @Test
    fun toggleDestination_togglesEnabledState() {
        val vm = StreamViewModel()
        vm.addDestination("YouTube", "rtmp://a.rtmp.youtube.com/live2", "key1")
        val id = vm.destinationRepository.destinations.value.first().id

        assertTrue(vm.destinationRepository.getById(id)!!.enabled)
        vm.toggleDestination(id)
        assertFalse(vm.destinationRepository.getById(id)!!.enabled)
        vm.toggleDestination(id)
        assertTrue(vm.destinationRepository.getById(id)!!.enabled)
    }

    // --- Streaming Validation ---

    @Test
    fun validateForStreaming_noDestinations_returnsError() {
        val vm = StreamViewModel()
        assertNotNull(vm.validateForStreaming())
    }

    @Test
    fun validateForStreaming_withEnabledDestination_returnsNull() {
        val vm = StreamViewModel()
        vm.addDestination("YouTube", "rtmp://a.rtmp.youtube.com/live2", "key1")
        assertNull(vm.validateForStreaming())
    }

    @Test
    fun validateForStreaming_allDisabled_returnsError() {
        val vm = StreamViewModel()
        vm.addDestination("YouTube", "rtmp://a.rtmp.youtube.com/live2", "key1")
        val id = vm.destinationRepository.destinations.value.first().id
        vm.toggleDestination(id)
        assertNotNull(vm.validateForStreaming())
    }

    @Test
    fun enabledManualDestinations_returnsEveryEnabledManualTarget() {
        val vm = StreamViewModel()
        vm.addDestination("Primary", "rtmp://one.example/live", "key1")
        vm.addDestination("Backup", "rtmps://two.example/live", "key2")
        vm.addDestination("Disabled", "rtmp://three.example/live", "key3")
        vm.toggleDestination(vm.destinationRepository.destinations.value.last().id)
        vm.addProviderDestination(StreamingProvider.TWITCH)

        assertEquals(
            listOf("Primary", "Backup"),
            vm.enabledManualDestinations().map { it.name },
        )
    }

    @Test
    fun enabledStreamEndpoints_combinesManualAndResolvedProviderTargets() {
        val vm = StreamViewModel()
        vm.addDestination("Manual", "rtmp://one.example/live", "key1")
        vm.addProviderDestination(StreamingProvider.TWITCH)
        vm.setProviderEndpoints(
            mapOf(DestinationType.TWITCH_OAUTH to "rtmp://live.twitch.tv/app/user-key"),
        )

        assertEquals(
            listOf(
                "rtmp://one.example/live/key1",
                "rtmp://live.twitch.tv/app/user-key",
            ),
            vm.enabledStreamEndpoints(),
        )
    }

    @Test
    fun enabledStreamEndpoints_excludesDisabledProviderTarget() {
        val vm = StreamViewModel()
        vm.addProviderDestination(StreamingProvider.TWITCH)
        val twitch = vm.destinationRepository.destinations.value.single()
        vm.toggleDestination(twitch.id)
        vm.setProviderEndpoints(
            mapOf(DestinationType.TWITCH_OAUTH to "rtmp://live.twitch.tv/app/user-key"),
        )

        assertTrue(vm.enabledStreamEndpoints().isEmpty())
    }

    @Test
    fun preparingSession_rejectsDestinationAndSettingsChanges() {
        val vm = StreamViewModel()
        vm.addDestination("Primary", "rtmps://example.com/live", "key")
        val destination = vm.destinationRepository.destinations.value.single()
        val originalVideo = vm.videoSettings.value
        val originalAudio = vm.audioSettings.value
        val originalMetadata = vm.streamMetadata.value

        assertTrue(vm.beginPreparing())

        assertEquals(
            "Stop streaming to change setup.",
            vm.addDestination("Other", "rtmps://other.example/live", "key"),
        )
        assertEquals(
            "Stop streaming to change setup.",
            vm.updateDestination(
                destination.id,
                "Changed",
                destination.rtmpUrl,
                destination.streamKey,
                destination.colorHex,
            ),
        )
        vm.toggleDestination(destination.id)
        vm.removeDestination(destination.id)
        vm.addProviderDestination(StreamingProvider.YOUTUBE)
        vm.updateVideoSettings(originalVideo.copy(fps = 60))
        vm.toggleMicrophone()
        vm.toggleSystemAudio()
        vm.updateStreamMetadata(originalMetadata.copy(title = "Changed"))

        assertEquals(listOf(destination), vm.destinationRepository.destinations.value)
        assertEquals(originalVideo, vm.videoSettings.value)
        assertEquals(originalAudio, vm.audioSettings.value)
        assertEquals(originalMetadata, vm.streamMetadata.value)
    }

    @Test
    fun audioControls_toggleSourcesIndependently() {
        val vm = StreamViewModel()

        vm.toggleMicrophone()
        assertFalse(vm.audioSettings.value.enableMicrophone)
        assertTrue(vm.audioSettings.value.enableSystemAudio)

        vm.toggleSystemAudio()
        assertFalse(vm.audioSettings.value.enableMicrophone)
        assertFalse(vm.audioSettings.value.enableSystemAudio)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun rapidSettingsChanges_persistLatestSnapshotLast() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val store = DelayedFirstSaveStore()
            val vm = StreamViewModel(store)
            advanceUntilIdle()

            vm.toggleMicrophone()
            runCurrent()
            vm.toggleMicrophone()
            advanceUntilIdle()

            assertEquals(2, store.saveCount)
            assertTrue(store.persisted.audioSettings.enableMicrophone)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun stoppedSession_allowsConfigurationChangesAgain() {
        val vm = StreamViewModel()
        assertTrue(vm.beginPreparing())
        vm.stopStreaming()

        assertNull(vm.addDestination("Primary", "rtmps://example.com/live", "key"))
        assertEquals(1, vm.destinationRepository.count())
    }

    // --- State Changes ---

    @Test
    fun stopStreaming_setsStoppedState() {
        val vm = StreamViewModel()
        vm.stopStreaming()
        assertEquals(StreamState.STOPPED, vm.streamState.value)
        assertEquals("Stream stopped", vm.statusMessage.value)
    }

    @Test
    fun onConnectionSuccess_setsStreamingState() {
        val vm = StreamViewModel()
        vm.onConnectionSuccess()
        assertEquals(StreamState.STREAMING, vm.streamState.value)
    }

    @Test
    fun onConnectionFailed_setsErrorState() {
        val vm = StreamViewModel()
        vm.onConnectionFailed("timeout")
        assertEquals(StreamState.ERROR, vm.streamState.value)
    }

    @Test
    fun onDisconnect_setsStoppedState() {
        val vm = StreamViewModel()
        vm.onDisconnect()
        assertEquals(StreamState.STOPPED, vm.streamState.value)
    }

    @Test
    fun userStop_isNotOverwrittenByDisconnectCallback() {
        val vm = StreamViewModel()

        vm.stopStreaming()
        vm.onDisconnect()

        assertEquals(StreamState.STOPPED, vm.streamState.value)
        assertEquals("Stream stopped", vm.statusMessage.value)
    }

    @Test
    fun onNewBitrate_updatesStats() {
        val vm = StreamViewModel()
        vm.onNewBitrate(5000000L)
        assertEquals(5000000L, vm.streamingStats.value.currentBitrate)
    }

    @Test
    fun startPreparedStream_withoutGoLiveRequest_isIgnored() {
        val vm = StreamViewModel()
        vm.addDestination("Primary", "rtmps://example.com/live", "key")

        vm.startPreparedStream()

        assertEquals(StreamState.IDLE, vm.streamState.value)
        assertEquals("Ready to stream", vm.statusMessage.value)
    }

    @Test
    fun startPreparedStream_duringLiveSession_doesNotRestart() {
        val vm = StreamViewModel()
        vm.onConnectionSuccess()

        vm.startPreparedStream()

        assertEquals(StreamState.STREAMING, vm.streamState.value)
        assertEquals("Live", vm.statusMessage.value)
    }

    @Test
    fun permissionResults_continueGoLiveOnlyWhilePreparing() {
        assertTrue(continuesGoLive(StreamState.PREPARING))
        StreamState.entries
            .filterNot { it == StreamState.PREPARING }
            .forEach { state -> assertFalse(continuesGoLive(state), state.name) }
    }

    @Test
    fun audioPermission_isRequiredForEveryActiveAudioSource() {
        assertFalse(
            requiresRecordAudio(AudioSettings(enableMicrophone = false, enableSystemAudio = false)),
        )
        assertTrue(
            requiresRecordAudio(AudioSettings(enableMicrophone = true, enableSystemAudio = false)),
        )
        assertTrue(
            requiresRecordAudio(AudioSettings(enableMicrophone = false, enableSystemAudio = true)),
        )
        assertTrue(
            requiresRecordAudio(AudioSettings(enableMicrophone = true, enableSystemAudio = true)),
        )
    }

    @Test
    fun mediaProjection_isRequiredOnlyForScreenOrModernPlaybackAudio() {
        val noAudio = AudioSettings(enableMicrophone = false, enableSystemAudio = false)
        val playbackAudio = noAudio.copy(enableSystemAudio = true)

        assertTrue(
            requiresMediaProjection(VideoSettings(source = VideoSource.SCREEN), noAudio, 35),
        )
        assertFalse(
            requiresMediaProjection(VideoSettings(source = VideoSource.BACK_CAMERA), noAudio, 35),
        )
        assertTrue(
            requiresMediaProjection(
                VideoSettings(source = VideoSource.FRONT_CAMERA),
                playbackAudio,
                35,
            ),
        )
        assertFalse(
            requiresMediaProjection(
                VideoSettings(source = VideoSource.FRONT_CAMERA),
                playbackAudio,
                28,
            ),
        )
    }

    @Test
    fun updateStreamMetadata_replacesGlobalMetadata() {
        val vm = StreamViewModel()
        val metadata = StreamMetadata(
            title = "Launch",
            description = "Release stream",
            privacyStatus = PrivacyStatus.UNLISTED,
            latencyMode = LatencyMode.LOW,
        )

        vm.updateStreamMetadata(metadata)

        assertEquals(metadata, vm.streamMetadata.value)
    }

    @Test
    fun providerAccount_hasExactlyOneToggleableDestination() {
        val vm = StreamViewModel()

        vm.addProviderDestination(StreamingProvider.YOUTUBE)
        vm.addProviderDestination(StreamingProvider.YOUTUBE)

        assertEquals(1, vm.destinationRepository.count())
        val destination = vm.destinationRepository.destinations.value.single()
        vm.toggleDestination(destination.id)
        assertFalse(vm.destinationRepository.getById(destination.id)!!.enabled)
    }

    @Test
    fun disconnectProvider_removesItsDestinationOnly() {
        val vm = StreamViewModel()
        vm.addProviderDestination(StreamingProvider.YOUTUBE)
        vm.addProviderDestination(StreamingProvider.TWITCH)

        vm.removeProviderDestination(StreamingProvider.YOUTUBE)

        assertEquals(
            listOf("Twitch"),
            vm.destinationRepository.destinations.value.map { it.name },
        )
    }


    @Test
    fun destinationStatus_lateCallbackAfterSessionCleanupIsIgnored() {
        val vm = StreamViewModel()
        vm.beginPreparing()
        vm.preparationFailed("Encoder failed")

        vm.updateDestinationStatus("dest-1", DestinationConnectionStatus.LIVE)

        assertTrue(vm.destinationStatuses.value.isEmpty())
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun beginPreparingRecording_locksConfigurationAndAllowsStreamTransition() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val vm = StreamViewModel()
        try {
            vm.addDestination("Primary", "rtmps://example.com/live", "key")
            val originalVideo = vm.videoSettings.value

            assertTrue(vm.beginPreparingRecording())
            assertEquals(RecordingState.PREPARING, vm.recordingState.value)

            vm.updateVideoSettings(originalVideo.copy(fps = 60))
            assertEquals(originalVideo, vm.videoSettings.value)

            vm.onRecordingStarted()
            runCurrent()
            assertEquals(RecordingState.RECORDING, vm.recordingState.value)
            assertTrue(vm.beginPreparing())
        } finally {
            vm.onRecordingStopped(saved = true, message = null)
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun activeStream_allowsPreparingRecording() {
        val vm = StreamViewModel()
        vm.onConnectionSuccess()

        assertTrue(vm.beginPreparingRecording())
        assertEquals(RecordingState.PREPARING, vm.recordingState.value)
        assertEquals(StreamState.STREAMING, vm.streamState.value)
    }

    @Test
    fun startPreparedRecording_withoutRecordRequest_isIgnored() {
        val vm = StreamViewModel()
        vm.startPreparedRecording()
        assertEquals(RecordingState.IDLE, vm.recordingState.value)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun recordingCallbacks_updateStateAndStatus() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val vm = StreamViewModel()
        try {
            assertTrue(vm.beginPreparingRecording())

            vm.onRecordingStarted()
            runCurrent()
            assertEquals(RecordingState.RECORDING, vm.recordingState.value)

            vm.onRecordingStopped(saved = true, message = null)
            runCurrent()
            assertEquals(RecordingState.STOPPED, vm.recordingState.value)
            assertEquals("Recording saved", vm.statusMessage.value)

            vm.onRecordingError("Low storage — partial recording saved", partialSaved = true)
            assertEquals(RecordingState.ERROR, vm.recordingState.value)
            assertEquals("Low storage — partial recording saved", vm.statusMessage.value)
        } finally {
            vm.onRecordingStopped(saved = true, message = null)
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun recordingErrorsWhileLive_showFailureWithoutEndingLiveStream() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val vm = StreamViewModel()
        try {
            vm.onConnectionSuccess()
            assertEquals(StreamState.STREAMING, vm.streamState.value)

            assertTrue(vm.beginPreparingRecording())
            vm.recordingPreparationFailed("Not enough free storage space to record")
            assertEquals(RecordingState.ERROR, vm.recordingState.value)
            assertEquals(StreamState.STREAMING, vm.streamState.value)
            assertEquals("Not enough free storage space to record", vm.statusMessage.value)

            assertTrue(vm.beginPreparingRecording())
            vm.onRecordingStarted()
            runCurrent()
            vm.onRecordingError("Could not publish recording to MediaStore", partialSaved = false)
            runCurrent()
            assertEquals(RecordingState.ERROR, vm.recordingState.value)
            assertEquals(StreamState.STREAMING, vm.streamState.value)
            assertEquals("Could not publish recording to MediaStore", vm.statusMessage.value)
        } finally {
            vm.onRecordingStopped(saved = true, message = null)
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun videoPauseState_survivesStreamStopWhileRecordingAndResumesCleanly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        var servicePaused = false
        val vm = StreamViewModel(
            pauseCaptureVideo = {
                servicePaused = true
                true
            },
            resumeCaptureVideo = {
                servicePaused = false
                true
            },
        )
        try {
            vm.onConnectionSuccess()
            vm.onRecordingStarted()
            runCurrent()

            vm.pauseVideo()
            assertTrue(servicePaused)
            assertTrue(vm.isVideoPaused.value)
            assertEquals(StreamState.PAUSED, vm.streamState.value)

            vm.stopStreaming()
            assertEquals(StreamState.STOPPED, vm.streamState.value)
            assertEquals(RecordingState.RECORDING, vm.recordingState.value)
            assertTrue(servicePaused)
            assertTrue(vm.isVideoPaused.value)
            assertEquals("Video hidden — recording", vm.statusMessage.value)

            vm.resumeVideo()
            assertFalse(servicePaused)
            assertFalse(vm.isVideoPaused.value)
            assertEquals("Recording", vm.statusMessage.value)

            vm.pauseVideo()
            assertTrue(vm.isVideoPaused.value)
            vm.onRecordingStopped(saved = true, message = null)
            runCurrent()
            assertFalse(vm.isVideoPaused.value)
        } finally {
            vm.onRecordingStopped(saved = true, message = null)
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun unmeasuredStorageNotice_surfacesWhenRecordingStarts() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val vm = StreamViewModel()
        try {
            vm.onRecordingStarted(LocalRecordingStorage.UNMEASURED_STORAGE_NOTICE)
            runCurrent()
            assertEquals(RecordingState.RECORDING, vm.recordingState.value)
            assertEquals(LocalRecordingStorage.UNMEASURED_STORAGE_NOTICE, vm.statusMessage.value)
        } finally {
            vm.onRecordingStopped(saved = true, message = null)
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun continuesRecording_isTrueOnlyWhilePreparing() {
        assertTrue(continuesRecording(RecordingState.PREPARING))
        RecordingState.entries
            .filterNot { it == RecordingState.PREPARING }
            .forEach { state -> assertFalse(continuesRecording(state), state.name) }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun syncFromService_restoresActiveRecordingAndStreamAndIgnoresIdleWhenPreparing() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val vm = StreamViewModel()
        try {
            // Must not clobber PREPARING when service hasn't started yet.
            assertTrue(vm.beginPreparingRecording())
            vm.syncFromService(
                ScreenCaptureService.SessionSnapshot(
                    isStreaming = false,
                    recordingState = RecordingState.IDLE,
                    recordingStartedAtMs = 0L,
                    recordingNotice = null,
                    isVideoPaused = false,
                ),
            )
            assertEquals(RecordingState.PREPARING, vm.recordingState.value)

            // Reopening after task removal restores active recording, elapsed time, pause state, and stream state.
            val reopenedVm = StreamViewModel()
            val startedAt = System.currentTimeMillis() - 12_000L
            reopenedVm.syncFromService(
                ScreenCaptureService.SessionSnapshot(
                    isStreaming = true,
                    recordingState = RecordingState.RECORDING,
                    recordingStartedAtMs = startedAt,
                    recordingNotice = LocalRecordingStorage.UNMEASURED_STORAGE_NOTICE,
                    isVideoPaused = true,
                ),
            )
            runCurrent()
            assertEquals(StreamState.PAUSED, reopenedVm.streamState.value)
            assertEquals(RecordingState.RECORDING, reopenedVm.recordingState.value)
            assertTrue(reopenedVm.isVideoPaused.value)
            assertTrue(reopenedVm.recordingElapsedSeconds.value >= 12L)
            assertEquals("Live — ${LocalRecordingStorage.UNMEASURED_STORAGE_NOTICE}", reopenedVm.statusMessage.value)
            reopenedVm.onRecordingStopped(saved = true, message = null)
            runCurrent()
        } finally {
            vm.onRecordingStopped(saved = true, message = null)
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun onRecordingStarted_isIgnoredWhileSavingAndBlockedFromStartingStreamWhileSaving() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val vm = StreamViewModel()
        try {
            vm.addDestination("Primary", "rtmps://example.com/live", "key")
            vm.syncFromService(
                ScreenCaptureService.SessionSnapshot(
                    isStreaming = false,
                    recordingState = RecordingState.SAVING,
                    recordingStartedAtMs = 0L,
                    recordingNotice = null,
                    isVideoPaused = false,
                ),
            )
            assertEquals(RecordingState.SAVING, vm.recordingState.value)
            assertFalse(vm.beginPreparing())

            vm.onRecordingStarted()
            runCurrent()
            assertEquals(RecordingState.SAVING, vm.recordingState.value)

            vm.onRecordingStopped(saved = true, message = null)
            assertEquals(RecordingState.STOPPED, vm.recordingState.value)
            assertTrue(vm.beginPreparing())
        } finally {
            vm.onRecordingStopped(saved = true, message = null)
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun storagePermission_isRequiredOnlyForDefaultMoviesOnApi28OrLower() {
        assertTrue(requiresStoragePermissionForRecording(null, 28))
        assertFalse(requiresStoragePermissionForRecording(null, 29))
        assertFalse(requiresStoragePermissionForRecording("content://tree/ogh", 28))
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun restoreDestinationsIfNeeded_preservesProviderDestinationsOnRecreationDuringRecording() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val vm = StreamViewModel()
        try {
            val manual = listOf(
                Destination(
                    id = "manual-1",
                    name = "Custom",
                    rtmpUrl = "rtmp://example.com/live",
                    streamKey = "key",
                ),
            )
            vm.restoreDestinationsIfNeeded(manual, setOf(StreamingProvider.YOUTUBE))
            assertEquals(2, vm.destinationRepository.count())

            vm.onRecordingStarted()
            runCurrent()

            // Simulate MainActivity recreation while recording locks configuration.
            vm.restoreDestinationsIfNeeded(manual, setOf(StreamingProvider.YOUTUBE))
            assertEquals(
                listOf("Custom", "YouTube"),
                vm.destinationRepository.destinations.value.map { it.name },
            )
        } finally {
            vm.onRecordingStopped(saved = true, message = null)
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun connectionSuccess_reconcilesVideoPauseFlagWhenPausedRecordingStoppedDuringPreparing() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        var servicePaused = false
        val vm = StreamViewModel(
            pauseCaptureVideo = {
                servicePaused = true
                true
            },
            queryCaptureVideoPaused = { servicePaused },
        )
        try {
            vm.addDestination("Primary", "rtmps://example.com/live", "key")
            vm.onRecordingStarted()
            runCurrent()
            vm.pauseVideo()
            assertTrue(vm.isVideoPaused.value)

            assertTrue(vm.beginPreparing())
            // Recording stops while Go Live is preparing fresh unpaused capture.
            servicePaused = false
            vm.onRecordingStopped(saved = true, message = null)
            assertTrue(vm.isVideoPaused.value)

            vm.onConnectionSuccess()
            assertFalse(vm.isVideoPaused.value)
            assertEquals(StreamState.STREAMING, vm.streamState.value)
            assertEquals("Live", vm.statusMessage.value)
        } finally {
            vm.onRecordingStopped(saved = true, message = null)
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun recordingStopWhileStreaming_surfacesLocalSaveResultAndPreservesLiveState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val vm = StreamViewModel()
        try {
            vm.onConnectionSuccess()
            vm.onRecordingStarted()
            runCurrent()

            vm.onRecordingStopped(saved = true, message = null)
            assertEquals(StreamState.STREAMING, vm.streamState.value)
            assertEquals("Live — recording saved", vm.statusMessage.value)

            vm.onRecordingStarted()
            runCurrent()
            vm.onRecordingStopped(saved = false, message = null)
            assertEquals(StreamState.STREAMING, vm.streamState.value)
            assertEquals("Live — recording discarded", vm.statusMessage.value)
        } finally {
            vm.stopStreaming()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun syncFromService_restoresCompletedOutcomeWhenFinalizationFinishedWhileUnbound() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val vm = StreamViewModel()
        try {
            vm.onRecordingStarted()
            runCurrent()

            vm.syncFromService(
                ScreenCaptureService.SessionSnapshot(
                    isStreaming = false,
                    recordingState = RecordingState.IDLE,
                    recordingStartedAtMs = 0L,
                    recordingNotice = null,
                    isVideoPaused = false,
                    lastRecordingOutcome = ScreenCaptureService.CompletedRecordingOutcome(
                        saved = true,
                        isError = false,
                        message = null,
                    ),
                ),
            )
            assertEquals(RecordingState.STOPPED, vm.recordingState.value)
            assertEquals("Recording saved", vm.statusMessage.value)
        } finally {
            Dispatchers.resetMain()
        }
    }
}

private class DelayedFirstSaveStore : AppSettingsStore {
    var saveCount = 0
    var persisted = AppSettings()

    override suspend fun load(): AppSettings = AppSettings()

    override suspend fun save(settings: AppSettings) {
        saveCount += 1
        if (saveCount == 1) delay(100)
        persisted = settings
    }
}
