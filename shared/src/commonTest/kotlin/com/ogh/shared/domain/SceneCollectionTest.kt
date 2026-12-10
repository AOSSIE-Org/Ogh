package com.ogh.shared.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

class SceneCollectionTest {

    private val main = Scene("main", "Main", VideoSource.SCREEN)
    private val cam = Scene("cam", "Camera", VideoSource.BACK_CAMERA)
    private val face = Scene("face", "Face", VideoSource.FRONT_CAMERA)
    private val three = SceneCollection(listOf(main, cam, face), activeSceneId = "cam")

    @Test
    fun default_isOneMainSceneUsingTheGivenSource() {
        val scenes = SceneCollection.default(VideoSource.FRONT_CAMERA)

        assertEquals(listOf(Scene("scene-main", "Main", VideoSource.FRONT_CAMERA)), scenes.scenes)
        assertEquals(scenes.scenes.single(), scenes.active)
    }

    @Test
    fun invalidCollections_cannotBeConstructed() {
        assertFailsWith<IllegalArgumentException> { SceneCollection(emptyList(), "main") }
        assertFailsWith<IllegalArgumentException> { SceneCollection(listOf(main, main), "main") }
        assertFailsWith<IllegalArgumentException> { SceneCollection(listOf(main), "missing") }
    }

    @Test
    fun added_appendsAndIgnoresAnUsedId() {
        val added = three.added(Scene("new", "New", VideoSource.SCREEN))

        assertEquals(listOf("main", "cam", "face", "new"), added.scenes.map(Scene::id))
        assertSame(three, three.added(main.copy(name = "Other")))
    }

    @Test
    fun renamed_keepsIdPositionAndSource() {
        val renamed = three.renamed("cam", "Desk")

        assertEquals(Scene("cam", "Desk", VideoSource.BACK_CAMERA), renamed.scenes[1])
        assertSame(three, three.renamed("missing", "Desk"))
    }

    @Test
    fun duplicated_insertsAfterTheOriginalWithANewIdAndUnusedName() {
        val once = three.duplicated("main", "main-2")
        val twice = once.duplicated("main", "main-3")

        assertEquals(listOf("main", "main-3", "main-2", "cam", "face"), twice.scenes.map(Scene::id))
        assertEquals("Main copy", once.find("main-2")?.name)
        assertEquals("Main copy 2", twice.find("main-3")?.name)
        assertEquals(VideoSource.SCREEN, twice.find("main-3")?.source)
        assertEquals("cam", twice.activeSceneId)
    }

    @Test
    fun duplicated_ignoresUnknownSceneOrUsedId() {
        assertSame(three, three.duplicated("missing", "new"))
        assertSame(three, three.duplicated("main", "cam"))
    }

    @Test
    fun copyName_staysWithinTheNameLimit() {
        val long = Scene("long", "x".repeat(SceneNames.MAX_LENGTH), VideoSource.SCREEN)

        val name = SceneNames.copyName(long.name, listOf(long))

        assertEquals(SceneNames.MAX_LENGTH, name.length)
        assertNull(SceneNames.validate(name, listOf(long)))
    }

    @Test
    fun moved_reordersAndIgnoresMovesPastEitherEnd() {
        assertEquals(listOf("cam", "main", "face"), three.moved("cam", -1).scenes.map(Scene::id))
        assertEquals(listOf("main", "face", "cam"), three.moved("cam", 1).scenes.map(Scene::id))
        assertSame(three, three.moved("main", -1))
        assertSame(three, three.moved("face", 1))
        assertSame(three, three.moved("missing", 1))
        assertSame(three, three.moved("cam", 0))
    }

    @Test
    fun removed_activatesTheNextSceneWhenTheActiveOneIsDeleted() {
        assertEquals("face", three.removed("cam").activeSceneId)
        assertEquals("cam", three.selected("face").removed("face").activeSceneId)
        assertEquals("cam", three.removed("main").activeSceneId)
    }

    @Test
    fun removed_neverDeletesTheLastSceneOrAnUnknownOne() {
        val single = SceneCollection(listOf(main), "main")

        assertSame(single, single.removed("main"))
        assertSame(three, three.removed("missing"))
    }

    @Test
    fun selected_ignoresUnknownScene() {
        assertEquals(main, three.selected("main").active)
        assertSame(three, three.selected("missing"))
    }

    @Test
    fun withActiveSource_changesOnlyTheActiveScene() {
        val changed = three.withActiveSource(VideoSource.SCREEN)

        assertEquals(listOf(main, cam.copy(source = VideoSource.SCREEN), face), changed.scenes)
    }

    @Test
    fun restore_dropsScenesWithoutAUsableIdAndRepairsTheActiveScene() {
        val restored = SceneCollection.restore(
            scenes = listOf(main, main.copy(name = "Duplicate id"), Scene("", "No id", VideoSource.SCREEN), cam),
            activeSceneId = "gone",
            fallbackSource = VideoSource.FRONT_CAMERA,
        )

        assertEquals(listOf(main, cam), restored.scenes)
        assertEquals("main", restored.activeSceneId)
    }

    @Test
    fun restore_makesPaddedAndCaseDuplicateNamesUniqueWithoutLosingScenes() {
        val overlay = SceneOverlay("logo", OverlayContent.Image("content://logo"), OverlayPosition.TOP_RIGHT.frame)
        val restored = SceneCollection.restore(
            scenes = listOf(
                Scene("a", "  Studio  ", VideoSource.SCREEN),
                Scene("b", "studio", VideoSource.BACK_CAMERA, overlays = listOf(overlay)),
                Scene("c", "STUDIO ", VideoSource.FRONT_CAMERA),
                Scene("d", "Studio 2", VideoSource.SCREEN),
            ),
            activeSceneId = "b",
            fallbackSource = VideoSource.SCREEN,
        )

        assertEquals(listOf("Studio", "studio 2", "STUDIO 3", "Studio 2 2"), restored.scenes.map(Scene::name))
        assertEquals(listOf("a", "b", "c", "d"), restored.scenes.map(Scene::id))
        assertEquals(listOf(overlay), restored.find("b")?.overlays)
        assertEquals("b", restored.activeSceneId)
        restored.scenes.forEach { scene ->
            assertNull(SceneNames.validate(scene.name, restored.scenes, editingId = scene.id), scene.name)
        }
    }

    @Test
    fun restore_repairsBlankAndOverlongNamesInsteadOfDroppingTheScene() {
        val restored = SceneCollection.restore(
            scenes = listOf(
                Scene("blank", "   ", VideoSource.SCREEN),
                Scene("long", "  " + "x".repeat(40), VideoSource.BACK_CAMERA),
                Scene("blank2", "", VideoSource.SCREEN),
            ),
            activeSceneId = null,
            fallbackSource = VideoSource.SCREEN,
        )

        assertEquals(listOf("Scene", "x".repeat(32), "Scene 2"), restored.scenes.map(Scene::name))
    }

    @Test
    fun restore_keepsAlreadyValidScenesUnchanged() {
        assertEquals(three, SceneCollection.restore(three.scenes, three.activeSceneId, VideoSource.SCREEN))
    }

    @Test
    fun restore_withNothingValid_isTheDefaultSceneUsingTheFallbackSource() {
        val restored = SceneCollection.restore(emptyList(), null, VideoSource.BACK_CAMERA)

        assertEquals(SceneCollection.default(VideoSource.BACK_CAMERA), restored)
    }

    @Test
    fun validate_rejectsBlankLongAndDuplicateNames() {
        val scenes = listOf(main, cam)

        assertEquals("Enter a scene name", SceneNames.validate("   ", scenes))
        assertEquals("Use 32 characters or fewer", SceneNames.validate("x".repeat(33), scenes))
        assertEquals("A scene with this name already exists", SceneNames.validate(" main ", scenes))
        assertNull(SceneNames.validate("MAIN", scenes, editingId = "main"))
        assertNull(SceneNames.validate("Interview", scenes))
    }
}
