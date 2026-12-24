package io.github.gazon1.syncengine.contract

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PushOutcomeTest {
    @Test
    fun partialBatchOutcomesKeepTheirOwnTypeAndOrder() {
        val batch =
            PushBatchResult(
                listOf(
                    PushOutcome.Accepted("p1", 1L),
                    PushOutcome.Conflict("p2", 2L),
                    PushOutcome.RetryableFailure("p3", "busy"),
                    PushOutcome.DeliveryUnknown("p4", "timeout"),
                    PushOutcome.TerminalRejected("p5", "invalid"),
                ),
            )

        assertEquals(5, batch.outcomes.size)
        assertTrue(batch.outcomes[0] is PushOutcome.Accepted)
        assertTrue(batch.outcomes[1] is PushOutcome.Conflict)
        assertTrue(batch.outcomes[2] is PushOutcome.RetryableFailure)
        assertTrue(batch.outcomes[3] is PushOutcome.DeliveryUnknown)
        assertTrue(batch.outcomes[4] is PushOutcome.TerminalRejected)

        assertEquals(
            listOf("p1", "p2", "p3", "p4", "p5"),
            batch.outcomes.map { it.patchId },
        )
    }

    @Test
    fun ambiguousDeliveryIsNotSuccessRetryableOrTerminalRejection() {
        val outcomes = listOf<PushOutcome>(PushOutcome.DeliveryUnknown("p1", "timeout"))

        assertTrue(outcomes[0] is PushOutcome.DeliveryUnknown)
        assertTrue(outcomes[0] !is PushOutcome.Accepted)
        assertTrue(outcomes[0] !is PushOutcome.Conflict)
        assertTrue(outcomes[0] !is PushOutcome.RetryableFailure)
        assertTrue(outcomes[0] !is PushOutcome.TerminalRejected)
        assertEquals("p1", outcomes[0].patchId)
        assertEquals("timeout", (outcomes[0] as PushOutcome.DeliveryUnknown).reasonCode)
    }

    @Test
    fun conflictIsNotTerminalRejection() {
        val outcomes = listOf<PushOutcome>(PushOutcome.Conflict("p1", 3L))

        assertTrue(outcomes[0] is PushOutcome.Conflict)
        assertTrue(outcomes[0] !is PushOutcome.TerminalRejected)
        assertTrue(outcomes[0] !is PushOutcome.Accepted)
        assertEquals(3L, (outcomes[0] as PushOutcome.Conflict).serverVersion)
    }

    @Test
    fun duplicatePatchIdsInOneBatchAreRejected() {
        assertFailsWith<IllegalArgumentException> {
            PushBatchResult(
                listOf(
                    PushOutcome.Accepted("p1", 1L),
                    PushOutcome.RetryableFailure("p1", "duplicate"),
                ),
            )
        }
    }

    @Test
    fun distinctPatchIdsAreAllowed() {
        val batch =
            PushBatchResult(
                listOf(
                    PushOutcome.Accepted("p1", 1L),
                    PushOutcome.DeliveryUnknown("p2", "timeout"),
                ),
            )
        assertEquals(2, batch.outcomes.size)
    }

    @Test
    fun blankOrNegativeOutcomeFieldsAreRejected() {
        assertFailsWith<IllegalArgumentException> { PushOutcome.Accepted(" ", null) }
        assertFailsWith<IllegalArgumentException> { PushOutcome.Conflict("p", -1L) }
        assertFailsWith<IllegalArgumentException> {
            PushOutcome.TerminalRejected("p", " ")
        }
        assertFailsWith<IllegalArgumentException> {
            PushOutcome.RetryableFailure("p", "")
        }
        assertFailsWith<IllegalArgumentException> {
            PushOutcome.DeliveryUnknown("p", " ")
        }
    }
}
