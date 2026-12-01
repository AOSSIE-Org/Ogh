package org.aossie.ogh

import com.ogh.shared.domain.LayerFrame
import com.ogh.shared.domain.OverlayContent
import com.ogh.shared.domain.OverlayPosition
import com.ogh.shared.domain.SceneOverlay
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SceneCompositorTest {

    private val target = FakeFilterTarget()
    private val compositor = SceneCompositor(target)

    private val logo = overlay("logo", OverlayContent.Image("content://logo"))
    private val title = overlay("title", OverlayContent.Text("Live", "#FFFFFF"))
    private val badge = overlay("badge", OverlayContent.Text("Guest", "#FACC15"))

    // --- Layout ---

    @Test
    fun fitOverlay_keepsAspectRatioCenteredInsideTheFrame() {
        // A square image in the full frame of a 16:9 canvas is pillarboxed.
        val rect = fitOverlay(LayerFrame(0f, 0f, 1f, 1f), 100, 100, 1280, 720)

        assertClose(PercentRect(x = 21.875f, y = 0f, width = 56.25f, height = 100f), rect)
    }

    @Test
    fun fitOverlay_wideContentInATallFrameIsLetterboxed() {
        // 400×100 text in a 0.3×0.3 corner frame: limited by the frame width.
        val rect = fitOverlay(LayerFrame(0.6f, 0.1f, 0.3f, 0.3f), 400, 100, 1000, 1000)

        assertClose(PercentRect(x = 60f, y = 21.25f, width = 30f, height = 7.5f), rect)
    }

    @Test
    fun overlayCanvas_isPortraitOnlyForAnUprightCameraPicture() {
        assertEquals(960 to 540, overlayCanvas(960, 540, portraitCameraPicture = false))
        assertEquals(540 to 960, overlayCanvas(960, 540, portraitCameraPicture = true))
    }

    @Test
    fun relayout_placesEveryDrawnOverlayAgainWithoutRecreatingIt() {
        compositor.apply(listOf(logo, title.copy(visible = false), badge))
        target.operations.clear()

        compositor.relayout()

        assertEquals(listOf("place logo", "place badge"), target.operations)
    }

    // --- Diffing ---

    @Test
    fun apply_drawsVisibleOverlaysBottomFirstAndSkipsHiddenOnes() {
        val unavailable = compositor.apply(listOf(logo, title.copy(visible = false), badge))

        assertTrue(unavailable.isEmpty())
        assertEquals(listOf("logo", "badge"), target.stack())
        assertEquals(listOf("logo", "badge"), compositor.drawnOverlayIds)
    }

    @Test
    fun apply_withTheSameOverlays_touchesNothing() {
        compositor.apply(listOf(logo, title))
        target.operations.clear()

        compositor.apply(listOf(logo, title))

        assertTrue(target.operations.isEmpty())
    }

    @Test
    fun apply_movingAnOverlay_onlyRepositionsItsFilter() {
        compositor.apply(listOf(logo, title))
        target.operations.clear()

        compositor.apply(listOf(logo.copy(frame = OverlayPosition.BOTTOM_LEFT.frame), title))

        assertEquals(listOf("place logo"), target.operations)
    }

    @Test
    fun apply_changingContent_replacesOnlyThatFilterInPlace() {
        compositor.apply(listOf(logo, title, badge))
        target.operations.clear()

        compositor.apply(listOf(logo, title.copy(content = OverlayContent.Text("Back soon", "#FFFFFF")), badge))

        assertEquals(listOf("remove title#1", "create title#2", "add 1 title#2"), target.operations)
        assertEquals(listOf("logo", "title", "badge"), target.stack())
    }

    @Test
    fun apply_reordering_redrawsOnlyTheOverlayThatMoved() {
        compositor.apply(listOf(logo, title, badge))
        target.operations.clear()

        compositor.apply(listOf(title, badge, logo))

        assertEquals(listOf("remove logo#1", "create logo#2", "add 2 logo#2"), target.operations)
        assertEquals(listOf("title", "badge", "logo"), target.stack())
    }

    @Test
    fun apply_switchingScenes_keepsSharedOverlaysAndInsertsNewOnesInOrder() {
        compositor.apply(listOf(logo, badge))
        target.operations.clear()

        compositor.apply(listOf(title, logo, badge))

        assertEquals(listOf("create title#1", "add 0 title#1"), target.operations)
        assertEquals(listOf("title", "logo", "badge"), target.stack())
    }

    @Test
    fun apply_unloadableContent_isReportedLeftOutAndRetried() {
        target.unloadable += "logo"

        assertEquals(setOf("logo"), compositor.apply(listOf(logo, title)))
        assertEquals(listOf("title"), target.stack())

        target.unloadable.clear()
        assertTrue(compositor.apply(listOf(logo, title)).isEmpty())
        assertEquals(listOf("logo", "title"), target.stack())
    }

    // --- Pause slate ---

    @Test
    fun slate_staysAboveOverlaysAddedWhileVideoIsHidden() {
        compositor.apply(listOf(logo))
        compositor.showSlate(target.slate())

        compositor.apply(listOf(logo, title))

        assertEquals(listOf("logo", "title", "slate"), target.stack())
    }

    @Test
    fun hidingTheSlate_leavesTheSceneUntouched() {
        compositor.apply(listOf(logo, title))
        compositor.showSlate(target.slate())
        target.operations.clear()

        compositor.hideSlate()

        assertEquals(listOf("remove slate#1"), target.operations)
        assertEquals(listOf("logo", "title"), target.stack())
        assertFalse(compositor.isSlateShown)
    }

    @Test
    fun reset_forgetsFiltersReleasedWithTheOldPipeline() {
        compositor.apply(listOf(logo, title))
        compositor.showSlate(target.slate())
        target.releaseEverything()

        compositor.reset()
        compositor.apply(listOf(logo, title))

        assertEquals(listOf("logo", "title"), target.stack())
        assertFalse(compositor.isSlateShown)
    }

    @Test
    fun describeOverlays_namesKindsOnly() {
        val description = describeOverlays(setOf("logo", "title"), listOf(logo, title, badge))

        assertEquals("image, text", description)
    }

    private fun overlay(id: String, content: OverlayContent) =
        SceneOverlay(id = id, content = content, frame = OverlayPosition.TOP_RIGHT.frame)

    private fun assertClose(expected: PercentRect, actual: PercentRect) {
        listOf(
            expected.x to actual.x,
            expected.y to actual.y,
            expected.width to actual.width,
            expected.height to actual.height,
        ).forEach { (e, a) -> assertEquals(e, a, 0.001f, "expected $expected but was $actual") }
    }
}

/** Records filter operations and mirrors the resulting GL filter stack. */
private class FakeFilterTarget : OverlayFilterTarget<FakeFilterTarget.Filter> {

    data class Filter(val name: String, val generation: Int) {
        override fun toString() = "$name#$generation"
    }

    val operations = mutableListOf<String>()
    val unloadable = mutableSetOf<String>()
    private val stack = mutableListOf<Filter>()
    private val generations = mutableMapOf<String, Int>()

    fun stack(): List<String> = stack.map(Filter::name)

    fun slate(): Filter = newFilter("slate")

    fun releaseEverything() = stack.clear()

    override fun create(overlay: SceneOverlay): Filter? {
        if (overlay.id in unloadable) return null
        return newFilter(overlay.id).also { operations += "create $it" }
    }

    override fun place(filter: Filter, overlay: SceneOverlay) {
        operations += "place ${filter.name}"
    }

    override fun add(index: Int, filter: Filter) {
        if (filter.name != "slate") operations += "add $index $filter"
        stack.add(index, filter)
    }

    override fun remove(filter: Filter) {
        operations += "remove $filter"
        check(stack.remove(filter)) { "$filter is not drawn" }
    }

    private fun newFilter(name: String): Filter {
        val generation = (generations[name] ?: 0) + 1
        generations[name] = generation
        return Filter(name, generation)
    }
}
