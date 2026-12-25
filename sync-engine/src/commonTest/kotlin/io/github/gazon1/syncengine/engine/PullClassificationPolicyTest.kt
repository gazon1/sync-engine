package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.ApplyOutcome
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The cursor-policy table of the pull, executed as one table.
 *
 * The table is the only place that says what the cursor does with an event and
 * how the event is counted. Every classification has exactly one row, and the
 * table is exhaustive over the classifications: a classification without a
 * policy does not compile, so this table cannot fall behind the
 * classifications without the build failing.
 */
class PullClassificationPolicyTest {
    private data class Case(
        val name: String,
        val classification: PullClassification,
        val expectedCursor: PullCursorDecision,
        val expectedTally: PullEventTally,
    )

    private val cases =
        listOf(
            Case(
                name = "applied",
                classification = PullClassification.Applied,
                expectedCursor = PullCursorDecision.Advance,
                expectedTally = PullEventTally.Applied,
            ),
            Case(
                name = "superseded",
                classification = PullClassification.Superseded,
                expectedCursor = PullCursorDecision.Advance,
                expectedTally = PullEventTally.Applied,
            ),
            Case(
                name = "safe skip",
                classification = PullClassification.SafeSkip(),
                expectedCursor = PullCursorDecision.Advance,
                expectedTally = PullEventTally.Dropped,
            ),
            Case(
                name = "transient failure",
                classification = PullClassification.TransientFailure("storage-busy"),
                expectedCursor = PullCursorDecision.Hold,
                expectedTally = PullEventTally.Dropped,
            ),
            Case(
                name = "unsupported",
                classification = PullClassification.Unsupported("unknown-protocol-version"),
                expectedCursor = PullCursorDecision.Hold,
                expectedTally = PullEventTally.NotCounted,
            ),
            Case(
                name = "corrupt",
                classification = PullClassification.Corrupt("unreadable-payload"),
                expectedCursor = PullCursorDecision.Hold,
                expectedTally = PullEventTally.NotCounted,
            ),
            Case(
                name = "scope gone",
                classification = PullClassification.ScopeGone,
                expectedCursor = PullCursorDecision.Hold,
                expectedTally = PullEventTally.NotCounted,
            ),
        )

    @Test
    fun everyClassificationHasExactlyOnePolicy() {
        for (case in cases) {
            val policy = PullCursorPolicyTable.forClassification(case.classification)
            assertEquals(case.expectedCursor, policy.cursor, case.name)
            assertEquals(case.expectedTally, policy.tally, case.name)
        }
    }

    @Test
    fun theTableCoversEveryClassification() {
        // The list of classifications of the table and the list of the
        // classifications of the pull are the same: the table knows no
        // classification the pull cannot produce, and the pull produces no
        // classification the table does not know.
        val known = cases.map { kindOf(it.classification) }.toSet()
        val produced =
            setOf(
                "applied",
                "superseded",
                "safe-skip",
                "transient-failure",
                "unsupported",
                "corrupt",
                "scope-gone",
            )
        assertEquals(known, produced)
    }

    @Test
    fun everyApplyOutcomeHasExactlyOneClassification() {
        val cases =
            listOf(
                ApplyOutcome.Applied to PullClassification.Applied,
                ApplyOutcome.Superseded to PullClassification.Superseded,
                ApplyOutcome.Skipped to PullClassification.SafeSkip(),
                ApplyOutcome.RetryableFailure("storage-busy") to
                    PullClassification.TransientFailure("storage-busy"),
                ApplyOutcome.Corrupt("unreadable-payload") to
                    PullClassification.Corrupt("unreadable-payload"),
                ApplyOutcome.Unsupported("unknown-protocol-version") to
                    PullClassification.Unsupported("unknown-protocol-version"),
                ApplyOutcome.ScopeGone to PullClassification.ScopeGone,
            )
        for ((outcome, expected) in cases) {
            assertEquals(expected, outcome.classification(), outcome.toString())
        }
    }

    @Test
    fun theReasonOfTheConsumerSurvivesTheClassification() {
        // The reason the consumer gave is the only place where its own
        // classification of the event survives, so it travels with the event
        // into the policy table.
        val failure = ApplyOutcome.RetryableFailure("storage-busy")
        val classification = failure.classification()
        assertEquals("storage-busy", (classification as PullClassification.TransientFailure).reason)
    }

    /** The name of the kind of a classification, without its reason. */
    private fun kindOf(classification: PullClassification): String =
        when (classification) {
            PullClassification.Applied -> "applied"
            PullClassification.Superseded -> "superseded"
            is PullClassification.SafeSkip -> "safe-skip"
            is PullClassification.TransientFailure -> "transient-failure"
            is PullClassification.Unsupported -> "unsupported"
            is PullClassification.Corrupt -> "corrupt"
            PullClassification.ScopeGone -> "scope-gone"
        }
}
