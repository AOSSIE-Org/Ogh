package org.aossie.ogh.data

import com.ogh.shared.domain.AppSettings
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.LatencyMode
import com.ogh.shared.domain.LayerCrop
import com.ogh.shared.domain.LayerFrame
import com.ogh.shared.domain.OverlayContent
import com.ogh.shared.domain.OverlayPosition
import com.ogh.shared.domain.SceneOverlay
import com.ogh.shared.domain.PrivacyStatus
import com.ogh.shared.domain.Resolution
import com.ogh.shared.domain.Scene
import com.ogh.shared.domain.SceneCollection
import com.ogh.shared.domain.StreamMetadata
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import org.junit.Test
import kotlin.test.assertEquals
import org.json.JSONObject

class SettingsJsonCodecTest {

    @Test
    fun roundTrip_preservesUserConfiguration() {
        val settings = AppSettings(
            videoSettings = VideoSettings(
                source = VideoSource.FRONT_CAMERA,
                resolution = Resolution.FHD_1080,
                fps = 60,
                bitrate = 6_000_000,
                lockOrientation = false,
                keepScreenAwake = false,
                pauseImageUri = "content://images/pause",
            ),
            audioSettings = AudioSettings(
                enableMicrophone = false,
                enableSystemAudio = true,
                bitrate = 192_000,
                sampleRate = 48_000,
                stereo = true,
            ),
            streamMetadata = StreamMetadata(
                title = "Launch",
                description = "Production stream",
                privacyStatus = PrivacyStatus.UNLISTED,
                latencyMode = LatencyMode.LOW,
            ),
        )

        assertEquals(settings, SettingsJsonCodec.decode(SettingsJsonCodec.encode(settings)))
    }

    @Test
    fun roundTrip_preservesScenesTheirOrderAndTheActiveScene() {
        val scenes = SceneCollection(
            scenes = listOf(
                Scene("scene-main", "Main", VideoSource.SCREEN),
                Scene("scene-desk", "Desk", VideoSource.BACK_CAMERA),
            ),
            activeSceneId = "scene-desk",
        )
        val settings = AppSettings(
            videoSettings = VideoSettings(source = VideoSource.BACK_CAMERA),
            scenes = scenes,
        )

        val decoded = SettingsJsonCodec.decode(SettingsJsonCodec.encode(settings))

        assertEquals(scenes, decoded.scenes)
        assertEquals(VideoSource.BACK_CAMERA, decoded.videoSettings.source)
        assertEquals(SettingsJsonCodec.SCHEMA_VERSION, JSONObject(SettingsJsonCodec.encode(settings)).getInt("schemaVersion"))
    }

    @Test
    fun decode_versionOneDocument_becomesOneMainSceneWithTheStoredSource() {
        val versionOne = """{"schemaVersion":1,"video":{"source":"FRONT_CAMERA","fps":60}}"""

        val decoded = SettingsJsonCodec.decode(versionOne)

        assertEquals(SceneCollection.default(VideoSource.FRONT_CAMERA), decoded.scenes)
        assertEquals(VideoSource.FRONT_CAMERA, decoded.videoSettings.source)
        assertEquals(60, decoded.videoSettings.fps)
    }

    @Test
    fun decode_activeSceneSourceWinsOverADisagreeingVideoSource() {
        val document = """{"schemaVersion":2,"video":{"source":"SCREEN"},
            "scenes":{"active":"cam","items":[{"id":"cam","name":"Cam","source":"BACK_CAMERA"}]}}"""

        assertEquals(VideoSource.BACK_CAMERA, SettingsJsonCodec.decode(document).videoSettings.source)
    }

    @Test
    fun decode_malformedScenes_keepTheValidOnesAndTheOtherSettings() {
        val document = """{"schemaVersion":2,"video":{"source":"SCREEN","fps":24},
            "scenes":{"active":"missing","items":[
              {"id":"a","name":"A","source":"SCREEN"},
              {"id":"b","name":"B","source":"HOLOGRAM"},
              {"id":"a","name":"A again","source":"SCREEN"},
              "not an object",
              {"id":"c","name":"","source":"FRONT_CAMERA"},
              {"id":"d","name":"D","source":"BACK_CAMERA"}]}}"""

        val decoded = SettingsJsonCodec.decode(document)

        assertEquals(listOf("a", "c", "d"), decoded.scenes.scenes.map(Scene::id))
        // A blank stored name is repaired rather than losing the scene.
        assertEquals("Scene", decoded.scenes.find("c")?.name)
        assertEquals("a", decoded.scenes.activeSceneId)
        assertEquals(24, decoded.videoSettings.fps)
    }

    @Test
    fun roundTrip_preservesOverlaysTheirOrderFramesAndVisibility() {
        val overlays = listOf(
            SceneOverlay("logo", OverlayContent.Image("content://images/logo"), OverlayPosition.TOP_RIGHT.frame),
            SceneOverlay(
                id = "title",
                content = OverlayContent.Text("Live now", "#FACC15"),
                frame = LayerFrame(0.1f, 0.2f, 0.5f, 0.25f),
                visible = false,
            ),
        )
        val scenes = SceneCollection(listOf(Scene("main", "Main", VideoSource.SCREEN, overlays)), "main")

        val decoded = SettingsJsonCodec.decode(SettingsJsonCodec.encode(AppSettings(scenes = scenes)))

        assertEquals(overlays, decoded.scenes.active.overlays)
    }

    @Test
    fun roundTrip_preservesRotationCropAndLock() {
        val overlays = listOf(
            SceneOverlay(
                id = "logo",
                content = OverlayContent.Image("content://images/logo"),
                frame = LayerFrame(0.2f, 0.1f, 0.4f, 0.3f),
                rotationDegrees = 22.5f,
                crop = LayerCrop(left = 0.1f, top = 0.05f, right = 0.2f, bottom = 0f),
                locked = true,
            ),
            SceneOverlay("title", OverlayContent.Text("Live now", "#FFFFFF"), OverlayPosition.BOTTOM_BAR.frame),
        )
        val scenes = SceneCollection(listOf(Scene("main", "Main", VideoSource.SCREEN, overlays)), "main")

        val decoded = SettingsJsonCodec.decode(SettingsJsonCodec.encode(AppSettings(scenes = scenes)))

        assertEquals(overlays, decoded.scenes.active.overlays)
    }

    @Test
    fun decode_overlayWithoutEditingFields_isUprightUncroppedAndUnlocked() {
        val document = """{"schemaVersion":3,"video":{"source":"SCREEN"},
            "scenes":{"active":"a","items":[{"id":"a","name":"A","source":"SCREEN","overlays":[
              {"id":"t","type":"text","text":"Hi","color":"#FFFFFF",
               "frame":{"x":0.1,"y":0.1,"width":0.3,"height":0.3}},
              {"id":"odd","type":"image","uri":"content://i","rotation":-90,"locked":"yes",
               "crop":{"left":0.8,"right":0.5},
               "frame":{"x":0.1,"y":0.5,"width":0.3,"height":0.3}}]}]}}"""

        val overlays = SettingsJsonCodec.decode(document).scenes.active.overlays

        assertEquals(listOf("t", "odd"), overlays.map(SceneOverlay::id))
        assertEquals(0f, overlays[0].rotationDegrees)
        assertEquals(LayerCrop.NONE, overlays[0].crop)
        assertEquals(false, overlays[0].locked)
        // Repaired, not dropped: the rotation is normalized and the impossible crop removed.
        assertEquals(270f, overlays[1].rotationDegrees)
        assertEquals(LayerCrop.NONE, overlays[1].crop)
    }

    @Test
    fun decode_versionTwoScene_hasNoOverlays() {
        val versionTwo = """{"schemaVersion":2,"video":{"source":"SCREEN"},
            "scenes":{"active":"a","items":[{"id":"a","name":"A","source":"SCREEN"}]}}"""

        assertEquals(emptyList(), SettingsJsonCodec.decode(versionTwo).scenes.active.overlays)
    }

    @Test
    fun decode_malformedOverlays_areDroppedWithoutLosingTheScene() {
        val document = """{"schemaVersion":3,"video":{"source":"SCREEN"},
            "scenes":{"active":"a","items":[{"id":"a","name":"A","source":"SCREEN","overlays":[
              {"id":"ok","type":"text","text":"Hi","color":"#FFFFFF",
               "frame":{"x":0.1,"y":0.1,"width":0.3,"height":0.3}},
              {"id":"video","type":"video","uri":"content://v",
               "frame":{"x":0,"y":0,"width":1,"height":1}},
              {"id":"no-frame","type":"image","uri":"content://i"},
              {"id":"partial","type":"image","uri":"content://i","frame":{"x":0.1}},
              {"id":"outside","type":"image","uri":"content://i",
               "frame":{"x":0.9,"y":0,"width":0.5,"height":0.5}}]}]}}"""

        val decoded = SettingsJsonCodec.decode(document)

        assertEquals(listOf("ok"), decoded.scenes.active.overlays.map(SceneOverlay::id))
        assertEquals("A", decoded.scenes.active.name)
    }

    @Test
    fun decode_duplicateAndPaddedNames_areMadeUniqueAndKeepTheirLayers() {
        val document = """{"schemaVersion":3,"video":{"source":"SCREEN","fps":50},
            "scenes":{"active":"b","items":[
              {"id":"a","name":" Studio ","source":"SCREEN"},
              {"id":"b","name":"STUDIO","source":"BACK_CAMERA","overlays":[
                {"id":"t","type":"text","text":"Hi","color":"#FFFFFF",
                 "frame":{"x":0.1,"y":0.1,"width":0.3,"height":0.3}}]}]}}"""

        val decoded = SettingsJsonCodec.decode(document)

        assertEquals(listOf("Studio", "STUDIO 2"), decoded.scenes.scenes.map(Scene::name))
        assertEquals(listOf("t"), decoded.scenes.active.overlays.map(SceneOverlay::id))
        assertEquals(VideoSource.BACK_CAMERA, decoded.videoSettings.source)
        assertEquals(50, decoded.videoSettings.fps)
    }

    @Test
    fun decode_corruptDocument_fallsBackToDefaults() {
        assertEquals(AppSettings(), SettingsJsonCodec.decode("not json"))
    }
}
