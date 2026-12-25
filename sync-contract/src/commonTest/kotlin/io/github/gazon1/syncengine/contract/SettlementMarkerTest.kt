package io.github.gazon1.syncengine.contract

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class SettlementMarkerTest {
    @Test
    fun markerCarriesTheExactExpectedMarkerText() {
        val marker = SyncInFlightMarker("patch-7")

        assertEquals("patch-7", marker.value)
        assertEquals(SyncInFlightMarker("patch-7"), marker)
        assertNotEquals(SyncInFlightMarker("patch-8"), marker)
    }

    @Test
    fun blankMarkerIsRejectedDeterministically() {
        assertFailsWith<IllegalArgumentException> { SyncInFlightMarker("") }
        assertFailsWith<IllegalArgumentException> { SyncInFlightMarker("   ") }
    }

    @Test
    fun markerIsNotConfusableWithTheOperationIdentityItGuards() {
        // The settlement map is keyed by the operation identity and holds the
        // expected marker. The marker of a claimed patch is that patch's id, but
        // the two stay different concepts: the marker type keeps them apart even
        // when both hold the same text.
        val patchId = "patch-7"
        val marker = SyncInFlightMarker(patchId)

        assertEquals(patchId, marker.value)
        assertEquals(mapOf(patchId to marker), mapOf(patchId to SyncInFlightMarker(patchId)))
        assertNotEquals<Any>(mapOf(patchId to patchId), mapOf(patchId to marker))
    }
}
