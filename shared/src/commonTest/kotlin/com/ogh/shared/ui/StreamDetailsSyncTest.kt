package com.ogh.shared.ui

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import com.ogh.shared.domain.LatencyMode
import com.ogh.shared.domain.PrivacyStatus
import com.ogh.shared.domain.StreamMetadata
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StreamDetailsSyncTest {

    @Test
    fun externalTextSync_ignoresInitialValueAndConsecutiveDuplicates() {
        val sync = ExternalTextSync("Ogh Live")

        assertFalse(sync.onLocalChange("Ogh Live"))
        assertTrue(sync.onLocalChange("Ogh Live 2"))
        assertFalse(sync.onLocalChange("Ogh Live 2"))
    }

    @Test
    fun externalTextSync_allowsReturningToInitialValueWhileEarlierEditIsPending() {
        val sync = ExternalTextSync("Ogh Live")

        assertTrue(sync.onLocalChange("Draft"))
        assertTrue(sync.onLocalChange("Ogh Live"))
        assertFalse(sync.onExternalValue("Draft"))
        assertFalse(sync.onExternalValue("Ogh Live"))
        assertFalse(sync.onLocalChange("Ogh Live"))
    }

    @Test
    fun externalTextSync_trimsPrefixOnCoalescedEchoAndKeepsNewerPendingEdits() {
        val sync = ExternalTextSync("A")

        assertTrue(sync.onLocalChange("AB"))
        assertTrue(sync.onLocalChange("ABC"))
        assertTrue(sync.onLocalChange("ABCD"))

        // Coalesced echo for "ABC" acknowledges "AB" and "ABC", leaving "ABCD" pending.
        assertFalse(sync.onExternalValue("ABC"))
        assertFalse(sync.onLocalChange("ABCD"))
        // Delayed echo for "ABCD" is also acknowledged cleanly.
        assertFalse(sync.onExternalValue("ABCD"))
        assertFalse(sync.onLocalChange("ABCD"))
    }

    @Test
    fun externalTextSync_unmatchedExternalValueReplacesLocalAndClearsPendingQueue() {
        val sync = ExternalTextSync("Initial")

        assertTrue(sync.onLocalChange("Local 1"))
        assertTrue(sync.onLocalChange("Local 2"))

        assertTrue(sync.onExternalValue("Remote Reset"))
        assertFalse(sync.onLocalChange("Remote Reset"))
        // Old pending values are cleared, so re-entering "Local 1" is treated as a fresh edit.
        assertTrue(sync.onLocalChange("Local 1"))
    }

    @Test
    fun streamDetailsSync_chipSelectionPreservesPendingTextAndBlocksDelayedFlowOverwrite() {
        val initial = StreamMetadata(
            title = "Ogh Live",
            description = "",
            privacyStatus = PrivacyStatus.PRIVATE,
            latencyMode = LatencyMode.NORMAL,
        )
        val sync = StreamDetailsSync(initial)
        val emitted = mutableListOf<StreamMetadata>()

        // User edits Title and immediately taps Privacy before snapshotFlow runs.
        sync.onPrivacySelected(
            title = "Edited Title",
            description = "",
            privacyStatus = PrivacyStatus.UNLISTED,
        )?.let(emitted::add)

        // Delayed snapshotFlow emission arrives for the same text; must not overwrite UNLISTED.
        assertNull(sync.onLocalTextChanged(title = "Edited Title", description = ""))

        assertEquals(
            listOf(
                initial.copy(
                    title = "Edited Title",
                    privacyStatus = PrivacyStatus.UNLISTED,
                ),
            ),
            emitted,
        )
    }

    @Test
    fun streamDetailsSync_rapidPrivacyAndLatencyChipsPreserveBothSelections() {
        val initial = StreamMetadata(
            title = "Ogh Live",
            description = "Desc",
            privacyStatus = PrivacyStatus.PRIVATE,
            latencyMode = LatencyMode.NORMAL,
        )
        val sync = StreamDetailsSync(initial)
        val emitted = mutableListOf<StreamMetadata>()

        sync.onPrivacySelected("New Title", "Desc", PrivacyStatus.PUBLIC)?.let(emitted::add)
        sync.onLatencySelected("New Title", "Desc", LatencyMode.ULTRA_LOW)?.let(emitted::add)

        // Intermediate external echo for privacy arrives while ULTRA_LOW is still pending.
        sync.onExternalPrivacy(PrivacyStatus.PUBLIC)
        // Editing description afterward still retains both PUBLIC and ULTRA_LOW.
        sync.onLocalTextChanged("New Title", "New Desc")?.let(emitted::add)

        assertEquals(
            listOf(
                initial.copy(title = "New Title", privacyStatus = PrivacyStatus.PUBLIC),
                initial.copy(
                    title = "New Title",
                    privacyStatus = PrivacyStatus.PUBLIC,
                    latencyMode = LatencyMode.ULTRA_LOW,
                ),
                StreamMetadata(
                    title = "New Title",
                    description = "New Desc",
                    privacyStatus = PrivacyStatus.PUBLIC,
                    latencyMode = LatencyMode.ULTRA_LOW,
                ),
            ),
            emitted,
        )
    }

    @Test
    fun streamDetailsSync_disposeFlushSendsUncollectedFinalEditOnlyOnce() {
        val initial = StreamMetadata(
            title = "Ogh Live",
            description = "",
            privacyStatus = PrivacyStatus.PRIVATE,
            latencyMode = LatencyMode.NORMAL,
        )
        val sync = StreamDetailsSync(initial)
        val titleState = TextFieldState(initial.title)
        val descriptionState = TextFieldState(initial.description)
        val emitted = mutableListOf<StreamMetadata>()

        // Simulate tapping chip first, then typing a final description edit and leaving immediately.
        sync.onLatencySelected(
            title = titleState.text.toString(),
            description = descriptionState.text.toString(),
            latencyMode = LatencyMode.LOW,
        )?.let(emitted::add)

        titleState.setTextAndPlaceCursorAtEnd("Final Title")
        descriptionState.setTextAndPlaceCursorAtEnd("Final Desc")

        // DisposableEffect.onDispose flush
        sync.onLocalTextChanged(
            title = titleState.text.toString(),
            description = descriptionState.text.toString(),
        )?.let(emitted::add)

        // Repeated flush or collector run with identical text does not emit a duplicate.
        assertNull(
            sync.onLocalTextChanged(
                title = titleState.text.toString(),
                description = descriptionState.text.toString(),
            ),
        )

        assertEquals(
            listOf(
                initial.copy(latencyMode = LatencyMode.LOW),
                StreamMetadata(
                    title = "Final Title",
                    description = "Final Desc",
                    privacyStatus = PrivacyStatus.PRIVATE,
                    latencyMode = LatencyMode.LOW,
                ),
            ),
            emitted,
        )
    }

    @Test
    fun streamDetailsSync_externalLoadUpdatesTextFieldsWithoutEchoingBackOnDispose() {
        val initial = StreamMetadata()
        val sync = StreamDetailsSync(initial)
        val titleState = TextFieldState(initial.title)
        val descriptionState = TextFieldState(initial.description)

        val loaded = StreamMetadata(
            title = "Loaded Title",
            description = "Loaded Desc",
            privacyStatus = PrivacyStatus.UNLISTED,
            latencyMode = LatencyMode.LOW,
        )

        assertTrue(sync.onExternalTitle(loaded.title))
        titleState.setTextAndPlaceCursorAtEnd(loaded.title)
        assertTrue(sync.onExternalDescription(loaded.description))
        descriptionState.setTextAndPlaceCursorAtEnd(loaded.description)
        sync.onExternalPrivacy(loaded.privacyStatus)
        sync.onExternalLatency(loaded.latencyMode)

        assertNull(
            sync.onLocalTextChanged(
                title = titleState.text.toString(),
                description = descriptionState.text.toString(),
            ),
        )
    }
}
