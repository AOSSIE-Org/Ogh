package org.aossie.ogh

import org.aossie.ogh.data.AppSettingsStore
import org.aossie.ogh.viewmodel.StreamViewModel
import com.ogh.shared.domain.AppSettings
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.LatencyMode
import com.ogh.shared.domain.LayerCrop
import com.ogh.shared.domain.LayerFrame
import com.ogh.shared.domain.OverlayContent
import com.ogh.shared.domain.OverlayPosition
import com.ogh.shared.domain.SceneOverlays
import com.ogh.shared.domain.PrivacyStatus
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

    // --- Scenes ---

    @Test
    fun scenes_startWithOneMainSceneMatchingTheVideoSource() {
        val vm = StreamViewModel()

        assertEquals(listOf("Main"), vm.scenes.value.scenes.map { it.name })
        assertEquals(vm.videoSettings.value.source, vm.scenes.value.active.source)
    }

    @Test
    fun addScene_validatesTheNameAndKeepsTheActiveScene() {
        val vm = StreamViewModel()

        assertEquals("Enter a scene name", vm.addScene(" ", VideoSource.SCREEN))
        assertEquals("A scene with this name already exists", vm.addScene("main", VideoSource.SCREEN))
        assertNull(vm.addScene("  Desk  ", VideoSource.BACK_CAMERA))

        assertEquals(listOf("Main", "Desk"), vm.scenes.value.scenes.map { it.name })
        assertEquals("Main", vm.scenes.value.active.name)
    }

    @Test
    fun renameDuplicateMoveAndDelete_keepSceneIdsStable() {
        val vm = StreamViewModel()
        vm.addScene("Desk", VideoSource.BACK_CAMERA)
        val desk = vm.scenes.value.scenes.last()

        assertNull(vm.renameScene(desk.id, "Studio"))
        assertNull(vm.duplicateScene(desk.id))
        vm.moveScene(desk.id, -1)

        val ids = vm.scenes.value.scenes.map { it.id }
        assertEquals(desk.id, ids.first())
        assertEquals(listOf("Studio", "Main", "Studio copy"), vm.scenes.value.scenes.map { it.name })
        assertEquals(3, ids.toSet().size)

        assertNull(vm.deleteScene(desk.id))
        assertEquals(listOf("Main", "Studio copy"), vm.scenes.value.scenes.map { it.name })
    }

    @Test
    fun invalidSceneOperations_returnErrorsAndChangeNothing() {
        val vm = StreamViewModel()
        val main = vm.scenes.value.active
        val before = vm.scenes.value

        assertEquals("Keep at least one scene", vm.deleteScene(main.id))
        assertEquals("Scene not found", vm.renameScene("missing", "Name"))
        assertEquals("Scene not found", vm.duplicateScene("missing"))
        assertEquals("Scene not found", vm.deleteScene("missing"))
        assertFalse(vm.selectScene("missing"))
        vm.moveScene(main.id, -1)

        assertEquals(before, vm.scenes.value)
    }

    @Test
    fun selectScene_beforeASession_appliesItsSource() {
        val vm = StreamViewModel()
        vm.addScene("Desk", VideoSource.BACK_CAMERA)
        val desk = vm.scenes.value.scenes.last()

        assertTrue(vm.selectScene(desk.id))

        assertEquals(desk.id, vm.scenes.value.activeSceneId)
        assertEquals(VideoSource.BACK_CAMERA, vm.videoSettings.value.source)
    }

    @Test
    fun sourceControls_editTheActiveScene() {
        val vm = StreamViewModel()
        vm.addScene("Desk", VideoSource.SCREEN)

        vm.updateVideoSettings(vm.videoSettings.value.copy(source = VideoSource.FRONT_CAMERA))

        assertEquals(VideoSource.FRONT_CAMERA, vm.scenes.value.active.source)
        assertEquals(VideoSource.SCREEN, vm.scenes.value.scenes.last().source)
    }

    @Test
    fun deletingTheActiveScene_appliesTheNewActiveScenesSource() {
        val vm = StreamViewModel()
        val main = vm.scenes.value.active
        vm.addScene("Desk", VideoSource.BACK_CAMERA)

        assertNull(vm.deleteScene(main.id))

        assertEquals("Desk", vm.scenes.value.active.name)
        assertEquals(VideoSource.BACK_CAMERA, vm.videoSettings.value.source)
    }

    @Test
    fun liveSession_locksSceneManagementButAllowsSameSourceSelection() {
        val vm = StreamViewModel()
        vm.addScene("Wide", VideoSource.SCREEN)
        vm.addScene("Desk", VideoSource.BACK_CAMERA)
        val (main, wide, desk) = vm.scenes.value.scenes
        vm.onConnectionSuccess()
        val before = vm.scenes.value

        assertEquals("Stop streaming to change setup.", vm.addScene("New", VideoSource.SCREEN))
        assertEquals("Stop streaming to change setup.", vm.renameScene(wide.id, "Changed"))
        assertEquals("Stop streaming to change setup.", vm.duplicateScene(wide.id))
        assertEquals("Stop streaming to change setup.", vm.deleteScene(wide.id))
        vm.moveScene(wide.id, -1)
        assertEquals(before, vm.scenes.value)

        // A scene with a different source needs the pipeline switch first.
        assertFalse(vm.selectScene(desk.id))
        assertEquals(main.id, vm.scenes.value.activeSceneId)

        // A scene with the captured source changes nothing in the pipeline.
        assertTrue(vm.selectScene(wide.id))
        assertEquals(wide.id, vm.scenes.value.activeSceneId)
        assertEquals(VideoSource.SCREEN, vm.videoSettings.value.source)
    }

    @Test
    fun preparingSession_rejectsSceneSelection() {
        val vm = StreamViewModel()
        vm.addScene("Wide", VideoSource.SCREEN)
        val wide = vm.scenes.value.scenes.last()

        assertTrue(vm.beginPreparing())

        assertFalse(vm.selectScene(wide.id))
        assertEquals("Main", vm.scenes.value.active.name)
    }

    @Test
    fun liveSwitchToAScene_withoutTheService_changesNothing() {
        val vm = StreamViewModel()
        vm.addScene("Desk", VideoSource.BACK_CAMERA)
        val desk = vm.scenes.value.scenes.last()
        vm.onConnectionSuccess()

        vm.switchLiveVideoSource(VideoSource.BACK_CAMERA, sceneId = desk.id)

        assertEquals("Streaming service is unavailable", vm.statusMessage.value)
        assertEquals("Main", vm.scenes.value.active.name)
        assertEquals(VideoSource.SCREEN, vm.videoSettings.value.source)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun sceneChanges_arePersistedWithTheSettingsSnapshot() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val store = DelayedFirstSaveStore()
            val vm = StreamViewModel(store)
            advanceUntilIdle()

            vm.addScene("Desk", VideoSource.BACK_CAMERA)
            vm.selectScene(vm.scenes.value.scenes.last().id)
            advanceUntilIdle()

            assertEquals(vm.scenes.value, store.persisted.scenes)
            assertEquals(VideoSource.BACK_CAMERA, store.persisted.videoSettings.source)
        } finally {
            Dispatchers.resetMain()
        }
    }

    // --- Scene overlays ---

    @Test
    fun overlays_areAddedOnTopOfTheirSceneWithStableIds() {
        val vm = StreamViewModel()
        val main = vm.scenes.value.active.id

        assertNull(vm.addImageOverlay(main, "content://images/logo"))
        assertNull(vm.addTextOverlay(main, "  Live now  ", "#FFFFFF"))
        val (logo, title) = vm.scenes.value.active.overlays

        assertEquals(OverlayContent.Image("content://images/logo"), logo.content)
        assertEquals(OverlayPosition.TOP_RIGHT.frame, logo.frame)
        assertEquals(OverlayContent.Text("Live now", "#FFFFFF"), title.content)
        assertEquals(OverlayPosition.BOTTOM_BAR.frame, title.frame)

        vm.setOverlayPosition(main, logo.id, OverlayPosition.TOP_LEFT)
        vm.toggleOverlayVisibility(main, title.id)
        vm.moveOverlay(main, logo.id, 1)
        assertNull(vm.updateTextOverlay(main, title.id, "Back soon", "#FACC15"))

        val overlays = vm.scenes.value.active.overlays
        assertEquals(listOf(title.id, logo.id), overlays.map { it.id })
        assertEquals(OverlayPosition.TOP_LEFT.frame, overlays.last().frame)
        assertEquals(OverlayContent.Text("Back soon", "#FACC15"), overlays.first().content)
        assertFalse(overlays.first().visible)
    }

    @Test
    fun invalidOverlayOperations_returnErrorsAndChangeNothing() {
        val vm = StreamViewModel()
        val main = vm.scenes.value.active.id
        vm.addImageOverlay(main, "content://images/logo")
        val logo = vm.scenes.value.active.overlays.single()
        val before = vm.scenes.value

        assertEquals("Enter some text", vm.addTextOverlay(main, " ", "#FFFFFF"))
        assertEquals("Scene not found", vm.addImageOverlay("missing", "content://x"))
        assertEquals("Layer not found", vm.updateTextOverlay(main, "missing", "Hi", "#FFFFFF"))
        assertNull(vm.updateTextOverlay(main, logo.id, "Not an image", "#FFFFFF"))
        assertNull(vm.removeOverlay(main, "missing"))

        assertEquals(before, vm.scenes.value)
    }

    @Test
    fun overlayLayout_isPlacedFreelyKeptInsideTheCanvasAndCropsOnlyImages() {
        val vm = StreamViewModel()
        val main = vm.scenes.value.active.id
        vm.addImageOverlay(main, "content://images/logo")
        vm.addTextOverlay(main, "Live", "#FFFFFF")
        val (logo, title) = vm.scenes.value.active.overlays

        assertNull(vm.updateOverlayLayout(main, logo.id, LayerFrame(0.9f, 0.1f, 0.3f, 0.2f), -45f))
        val placed = vm.scenes.value.active.overlays.first()
        assertEquals(LayerFrame(0.7f, 0.1f, 0.3f, 0.2f), placed.frame)
        assertEquals(315f, placed.rotationDegrees)
        assertEquals("This position can't be used", vm.updateOverlayLayout(main, logo.id, placed.frame, Float.NaN))

        val crop = LayerCrop(left = 0.1f, bottom = 0.2f)
        assertNull(vm.setOverlayCrop(main, logo.id, crop))
        assertEquals(crop, vm.scenes.value.active.overlays.first().crop)
        assertEquals("Only image layers can be cropped", vm.setOverlayCrop(main, title.id, crop))
        assertEquals(
            "Keep at least 10 % of the image in each direction",
            vm.setOverlayCrop(main, logo.id, LayerCrop(left = 0.5f, right = 0.45f)),
        )
    }

    @Test
    fun lockedOverlay_keepsItsPlacementAndCannotBeRemoved() {
        val vm = StreamViewModel()
        val main = vm.scenes.value.active.id
        vm.addImageOverlay(main, "content://images/logo")
        vm.addTextOverlay(main, "Live", "#FFFFFF")
        val logo = vm.scenes.value.active.overlays.first()
        vm.setOverlayLocked(main, logo.id, true)
        val locked = vm.scenes.value.active.overlays.first()

        assertEquals("Unlock this layer to change it", vm.updateOverlayLayout(main, logo.id, LayerFrame(0f, 0f, 1f, 1f), 0f))
        assertEquals("Unlock this layer to change it", vm.setOverlayCrop(main, logo.id, LayerCrop(left = 0.1f)))
        vm.setOverlayPosition(main, logo.id, OverlayPosition.CENTER)
        assertNull(vm.removeOverlay(main, logo.id))
        assertEquals(locked, vm.scenes.value.active.overlays.first())

        // Hiding, reordering and unlocking still work.
        vm.toggleOverlayVisibility(main, logo.id)
        vm.moveOverlay(main, logo.id, 1)
        assertFalse(vm.scenes.value.active.overlays.last().visible)
        vm.setOverlayLocked(main, logo.id, false)
        assertNull(vm.updateOverlayLayout(main, logo.id, OverlayPosition.CENTER.frame, 90f))
        assertEquals(logo.id, vm.removeOverlay(main, logo.id)?.id)
    }

    @Test
    fun overlayEditing_isLockedWhileLive() {
        val vm = StreamViewModel()
        val main = vm.scenes.value.active.id
        vm.addImageOverlay(main, "content://images/logo")
        val logo = vm.scenes.value.active.overlays.first()
        vm.onConnectionSuccess()

        assertEquals("Stop streaming to change setup.", vm.updateOverlayLayout(main, logo.id, OverlayPosition.CENTER.frame, 0f))
        assertEquals("Stop streaming to change setup.", vm.setOverlayCrop(main, logo.id, LayerCrop(left = 0.1f)))
        vm.setOverlayLocked(main, logo.id, true)
        assertEquals(logo, vm.scenes.value.active.overlays.first())
    }

    @Test
    fun overlayLimit_isReportedWhenTheSceneIsFull() {
        val vm = StreamViewModel()
        val main = vm.scenes.value.active.id
        repeat(SceneOverlays.MAX_PER_SCENE) { vm.addTextOverlay(main, "Layer $it", "#FFFFFF") }

        assertEquals("A scene can have up to 5 layers", vm.addImageOverlay(main, "content://x"))
        assertEquals(SceneOverlays.MAX_PER_SCENE, vm.scenes.value.active.overlays.size)
    }

    @Test
    fun liveSession_locksOverlayEditing() {
        val vm = StreamViewModel()
        val main = vm.scenes.value.active.id
        vm.addTextOverlay(main, "Live", "#FFFFFF")
        val title = vm.scenes.value.active.overlays.single()
        vm.onConnectionSuccess()
        val before = vm.scenes.value

        assertEquals("Stop streaming to change setup.", vm.addTextOverlay(main, "New", "#FFFFFF"))
        assertEquals("Stop streaming to change setup.", vm.updateTextOverlay(main, title.id, "X", "#FFFFFF"))
        vm.setOverlayPosition(main, title.id, OverlayPosition.CENTER)
        vm.toggleOverlayVisibility(main, title.id)
        vm.moveOverlay(main, title.id, -1)
        assertNull(vm.removeOverlay(main, title.id))

        assertEquals(before, vm.scenes.value)
    }

    @Test
    fun imageUse_isTrackedAcrossScenes() {
        val vm = StreamViewModel()
        val main = vm.scenes.value.active.id
        vm.addImageOverlay(main, "content://images/logo")
        vm.duplicateScene(main)
        val copy = vm.scenes.value.scenes.last()

        vm.removeOverlay(main, vm.scenes.value.active.overlays.single().id)
        assertTrue(vm.isImageUsedByScenes("content://images/logo"))

        vm.deleteScene(copy.id)
        assertFalse(vm.isImageUsedByScenes("content://images/logo"))
    }

    @Test
    fun unreadableLayer_isWarnedAboutBeforeGoLiveWithoutTouchingTheStatus() {
        val vm = StreamViewModel()
        val main = vm.scenes.value.active.id
        vm.addImageOverlay(main, "content://images/logo")
        val logo = vm.scenes.value.active.overlays.single()

        vm.updateUnavailableOverlays(setOf(logo.id))

        assertEquals("1 layer in Main can't be shown", vm.layerWarning.value)
        assertEquals("Ready to stream", vm.statusMessage.value)
    }

    @Test
    fun layerWarning_survivesConnectionCallbacksAndOperationErrorsWhileLive() {
        val vm = StreamViewModel()
        val main = vm.scenes.value.active.id
        vm.addImageOverlay(main, "content://images/a")
        vm.addImageOverlay(main, "content://images/b")
        val ids = vm.scenes.value.active.overlays.map { it.id }.toSet()
        vm.updateUnavailableOverlays(ids)

        vm.onConnectionSuccess()
        vm.pauseVideo() // no service: an operation error is reported in the status

        assertEquals("2 layers in Main can't be shown", vm.layerWarning.value)
        assertEquals("Could not hide video", vm.statusMessage.value)
    }

    @Test
    fun layerWarning_clearsWhenTheImageRecovers() {
        val vm = StreamViewModel()
        val main = vm.scenes.value.active.id
        vm.addImageOverlay(main, "content://images/logo")
        vm.updateUnavailableOverlays(setOf(vm.scenes.value.active.overlays.single().id))

        vm.updateUnavailableOverlays(emptySet())

        assertNull(vm.layerWarning.value)
    }

    @Test
    fun layerWarning_countsOnlyVisibleLayersOfTheActiveScene() {
        val vm = StreamViewModel()
        val main = vm.scenes.value.active.id
        vm.addImageOverlay(main, "content://images/logo")
        val logo = vm.scenes.value.active.overlays.single()
        vm.addScene("Desk", VideoSource.SCREEN)
        vm.updateUnavailableOverlays(setOf(logo.id))

        vm.toggleOverlayVisibility(main, logo.id)
        assertNull(vm.layerWarning.value)

        vm.toggleOverlayVisibility(main, logo.id)
        assertEquals("1 layer in Main can't be shown", vm.layerWarning.value)

        // A report for the previous scene's layer does not warn about the new one.
        vm.selectScene(vm.scenes.value.scenes.last().id)
        assertNull(vm.layerWarning.value)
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
