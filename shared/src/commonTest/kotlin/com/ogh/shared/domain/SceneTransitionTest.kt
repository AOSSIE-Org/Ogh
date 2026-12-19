package com.ogh.shared.domain

import com.ogh.shared.ui.transitionDurationLabel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SceneTransitionTest {

    @Test
    fun default_isACutSoExistingSetupsKeepSwitchingImmediately() {
        assertEquals(SceneTransition(SceneTransitionType.CUT, 500), SceneTransition())
    }

    @Test
    fun restore_fallsBackToDefaultsForUnknownOrMissingValues() {
        assertEquals(SceneTransition(SceneTransitionType.FADE, 1000), SceneTransition.restore("FADE", 1000))
        assertEquals(SceneTransition(SceneTransitionType.CUT, 1000), SceneTransition.restore("WIPE", 1000))
        assertEquals(SceneTransition(SceneTransitionType.FADE, 500), SceneTransition.restore("FADE", 750))
        assertEquals(SceneTransition(), SceneTransition.restore(null, null))
    }

    @Test
    fun onlyOfferedDurationsCanBeConstructed() {
        assertFailsWith<IllegalArgumentException> { SceneTransition(SceneTransitionType.FADE, 5_000) }
    }

    @Test
    fun durationLabels_areShortSeconds() {
        assertEquals(listOf("0.25 s", "0.5 s", "1 s"), SceneTransition.DURATIONS_MS.map(::transitionDurationLabel))
    }
}
