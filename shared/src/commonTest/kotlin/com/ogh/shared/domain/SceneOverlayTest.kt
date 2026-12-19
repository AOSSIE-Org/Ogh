package com.ogh.shared.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SceneOverlayTest {

    private val logo = overlay("logo", OverlayContent.Image("content://images/logo"))
    private val title = overlay("title", OverlayContent.Text("Live now", "#FFFFFF"))
    private val scenes = SceneCollection(
        scenes = listOf(
            Scene("main", "Main", VideoSource.SCREEN, overlays = listOf(logo, title)),
            Scene("cam", "Camera", VideoSource.BACK_CAMERA),
        ),
        activeSceneId = "main",
    )

    @Test
    fun overlayAdded_putsTheOverlayOnTopOfOnlyThatScene() {
        val badge = overlay("badge", OverlayContent.Text("Guest", "#FACC15"))

        val added = scenes.overlayAdded("cam", badge)

        assertEquals(listOf(badge), added.find("cam")?.overlays)
        assertEquals(listOf(logo, title), added.find("main")?.overlays)
    }

    @Test
    fun overlayAdded_ignoresAnUsedIdUnknownSceneAndTheLimit() {
        assertSame(scenes, scenes.overlayAdded("main", logo.copy(visible = false)))
        assertSame(scenes, scenes.overlayAdded("missing", logo))

        var full = scenes
        repeat(SceneOverlays.MAX_PER_SCENE) { full = full.overlayAdded("cam", overlay("o$it", title.content)) }
        assertSame(full, full.overlayAdded("cam", overlay("extra", title.content)))
        assertEquals(SceneOverlays.MAX_PER_SCENE, full.find("cam")?.overlays?.size)
    }

    @Test
    fun overlayMoved_changesDrawingOrderAndIgnoresMovesPastEitherEnd() {
        assertEquals(listOf(title, logo), scenes.overlayMoved("main", "logo", 1).find("main")?.overlays)
        assertEquals(listOf(title, logo), scenes.overlayMoved("main", "title", -1).find("main")?.overlays)
        assertSame(scenes, scenes.overlayMoved("main", "title", 1))
        assertSame(scenes, scenes.overlayMoved("main", "logo", -1))
        assertSame(scenes, scenes.overlayMoved("main", "missing", 1))
    }

    @Test
    fun overlayUpdatedAndRemoved_keepTheOtherOverlays() {
        val hidden = scenes.overlayUpdated("main", logo.copy(visible = false))
        val removed = scenes.overlayRemoved("main", "logo")

        assertEquals(listOf(logo.copy(visible = false), title), hidden.find("main")?.overlays)
        assertEquals(listOf(title), removed.find("main")?.overlays)
        assertSame(scenes, scenes.overlayRemoved("main", "missing"))
    }

    @Test
    fun duplicatedScene_copiesItsOverlays() {
        val duplicated = scenes.duplicated("main", "main-copy")

        assertEquals(listOf(logo, title), duplicated.find("main-copy")?.overlays)
    }

    @Test
    fun restore_dropsInvalidDuplicateAndSurplusOverlays() {
        val valid = (0 until SceneOverlays.MAX_PER_SCENE + 2).map { overlay("t$it", title.content) }
        val invalid = listOf(
            overlay("", title.content),
            overlay("no-uri", OverlayContent.Image(" ")),
            overlay("blank-text", OverlayContent.Text("  ", "#FFFFFF")),
            overlay("bad-color", OverlayContent.Text("Hi", "white")),
            title.copy(id = "off-frame", frame = LayerFrame(0.8f, 0f, 0.5f, 0.5f)),
            title.copy(id = "no-size", frame = LayerFrame(0f, 0f, 0f, 0.5f)),
            title.copy(id = "nan", frame = LayerFrame(Float.NaN, 0f, 0.5f, 0.5f)),
        )

        val restored = SceneCollection.restore(
            scenes = listOf(Scene("main", "Main", VideoSource.SCREEN, invalid + valid.first() + valid)),
            activeSceneId = "main",
            fallbackSource = VideoSource.SCREEN,
        )

        assertEquals(valid.take(SceneOverlays.MAX_PER_SCENE), restored.active.overlays)
    }

    @Test
    fun restore_repairsRotationAndCropInsteadOfDroppingTheLayer() {
        val crop = LayerCrop(left = 0.1f, top = 0.2f)
        val overlays = listOf(
            logo.copy(id = "turned", rotationDegrees = -90f, crop = crop, locked = true),
            logo.copy(id = "nan-rotation", rotationDegrees = Float.NaN),
            logo.copy(id = "over-cropped", crop = LayerCrop(left = 0.5f, right = 0.5f)),
            title.copy(id = "cropped-text", crop = crop),
        )

        val restored = SceneCollection.restore(
            scenes = listOf(Scene("main", "Main", VideoSource.SCREEN, overlays)),
            activeSceneId = "main",
            fallbackSource = VideoSource.SCREEN,
        ).active.overlays.associateBy(SceneOverlay::id)

        assertEquals(4, restored.size)
        assertEquals(270f, restored.getValue("turned").rotationDegrees)
        assertEquals(crop, restored.getValue("turned").crop)
        assertTrue(restored.getValue("turned").locked)
        assertEquals(0f, restored.getValue("nan-rotation").rotationDegrees)
        assertEquals(LayerCrop.NONE, restored.getValue("over-cropped").crop)
        assertEquals(LayerCrop.NONE, restored.getValue("cropped-text").crop)
    }

    @Test
    fun isValid_checksRotationAndCrop() {
        assertTrue(SceneOverlays.isValid(logo.copy(rotationDegrees = 359.5f, crop = LayerCrop(0.45f, 0f, 0.45f, 0f))))
        assertFalse(SceneOverlays.isValid(logo.copy(rotationDegrees = 360f)))
        assertFalse(SceneOverlays.isValid(logo.copy(crop = LayerCrop(left = 0.46f))))
        assertFalse(SceneOverlays.isValid(logo.copy(crop = LayerCrop(top = -0.1f))))
        assertFalse(SceneOverlays.isValid(title.copy(crop = LayerCrop(left = 0.1f))))
    }

    @Test
    fun validateText_rejectsBlankAndLongText() {
        assertEquals("Enter some text", SceneOverlays.validateText("   "))
        assertEquals("Use 80 characters or fewer", SceneOverlays.validateText("x".repeat(81)))
        assertNull(SceneOverlays.validateText("  Back in five  "))
    }

    @Test
    fun presets_areValidFramesAndRecognizedBack() {
        OverlayPosition.entries.forEach { position ->
            assertTrue(position.frame.isValid, position.name)
            assertEquals(position, OverlayPosition.of(position.frame))
        }
        assertNull(OverlayPosition.of(LayerFrame(0.1f, 0.1f, 0.2f, 0.2f)))
        assertFalse(LayerFrame(0.5f, 0.5f, 0.6f, 0.2f).isValid)
    }

    private fun overlay(id: String, content: OverlayContent) =
        SceneOverlay(id = id, content = content, frame = OverlayPosition.TOP_RIGHT.frame)
}
