package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.ApplyOutcome
import io.github.gazon1.syncengine.contract.SyncDiagnosticOutcome

/**
 * What one pulled event turned out to be.
 *
 * A classification is only the fact. What the fact means for the cursor and
 * for the counts of the pull is a separate question, and it has exactly one
 * answer per fact: the cursor-policy table ([PullCursorPolicyTable]). The pull
 * asks the table what to do, and the table is the one place that says it.
 *
 * The classification carries the reason of the outcome, so that the error the
 * pull reports is the error the event produced and not a guess made further
 * down.
 */
internal sealed interface PullClassification {
    /** The event was applied to the local state of the consumer. */
    data object Applied : PullClassification

    /**
     * A newer version of the document was already applied, so this event is
     * obsolete. The change is in the local state, and the event is not needed
     * again. This is also the outcome of the redelivery of an event that was
     * already applied: the state of the event is already represented in the
     * local state, equal versions included.
     */
    data object Superseded : PullClassification

    /**
     * The event was not applied and this build will not apply it later either,
     * but the feed must not stop for it: the cursor may pass it.
     *
     * [reason] is the stable reason of the consumer's decision, or null when
     * the consumer has none.
     */
    data class SafeSkip(
        val reason: String? = null,
    ) : PullClassification

    /**
     * The event was not applied and a later attempt might succeed. The cursor
     * holds before it, so the server offers the event again.
     *
     * [reason] is the stable reason of the consumer's failure, or null when the
     * consumer has none.
     */
    data class TransientFailure(
        val reason: String? = null,
    ) : PullClassification

    /**
     * The event was delivered and this build cannot read it. The cursor holds:
     * the event is neither consumed nor discarded.
     */
    data class Unsupported(
        val reason: String,
    ) : PullClassification

    /**
     * The document arrived malformed. The event goes on the diagnostic shelf,
     * and the cursor holds before it.
     */
    data class Corrupt(
        val reason: String,
    ) : PullClassification

    /**
     * The scope of this pull is gone: it was deleted or recreated while the
     * pull was running. Nothing this pull writes can be kept, so the pull
     * stops here.
     */
    data object ScopeGone : PullClassification
}

/** Whether the cursor may pass an event. */
internal enum class PullCursorDecision {
    /** The event is behind us: the cursor may move past it. */
    Advance,

    /** The event is not dealt with: the cursor stays before it. */
    Hold,
}

/** How an event is counted in the summary of the pull. */
internal enum class PullEventTally {
    /** The change is in the local state. */
    Applied,

    /** The change is not in the local state, and the feed carries on. */
    Dropped,

    /** Not counted either way: the pull stopped at this event. */
    NotCounted,
}

/**
 * What the cursor does with an event of a given classification, how the event
 * is counted, and what the phase reports about it.
 *
 * Every fact about a classification has exactly one row here: the effect on the
 * cursor, the effect on the counts, the diagnostics of the event and the reason
 * code of the pull result. The phases ask the table and do what it says, so a
 * classification cannot be reported in one place and counted in another.
 */
internal data class PullCursorPolicy(
    /** What the cursor does with the event. */
    val cursor: PullCursorDecision,
    /** How the event is counted in the summary of the pull. */
    val tally: PullEventTally,
    /** The typed outcome the phase reports for the event. */
    val diagnosticOutcome: SyncDiagnosticOutcome,
    /** The stable engine reason code of the event. */
    val diagnosticReason: String,
    /** The reason code the pull reports when it stops at the event. */
    val resultReason: String,
)

/**
 * The cursor-policy table: one row per classification, saying what the cursor
 * does and how the event is counted.
 *
 * The fact and the effect are separated on purpose. The classification says
 * what happened to an event, and this table says what happens to the cursor
 * and to the counts because of it. The table is the only place that says it,
 * and a classification that is not in it has no policy at all, which is a
 * compile-time fact and not a silent default: adding an outcome without a
 * policy does not compile.
 *
 * | Classification   | Cursor  | Counted as  |
 * |------------------|---------|-------------|
 * | Applied          | Advance | Applied     |
 * | Superseded       | Advance | Applied     |
 * | SafeSkip         | Advance | Dropped     |
 * | TransientFailure | Hold    | Dropped     |
 * | Unsupported      | Hold    | Not counted |
 * | Corrupt          | Hold    | Not counted |
 * | ScopeGone        | Hold    | Not counted |
 *
 * Two rows are worth reading twice.
 *
 * *Superseded* counts as applied because the change is in the local state,
 * and the cursor advances because the event is not needed again.
 *
 * *TransientFailure* counts as dropped but still holds the cursor. The event
 * was not applied, so saying so is honest; but it is not consumed either, so
 * the cursor stays before it and the server offers it again.
 */
internal object PullCursorPolicyTable {
    /** The policy of one classification. */
    fun forClassification(classification: PullClassification): PullCursorPolicy =
        when (classification) {
            PullClassification.Applied -> {
                PullCursorPolicy(
                    cursor = PullCursorDecision.Advance,
                    tally = PullEventTally.Applied,
                    diagnosticOutcome = SyncDiagnosticOutcome.SUCCEEDED,
                    diagnosticReason = SyncDiagnosticReasons.APPLIED,
                    resultReason = SAFE_REASON,
                )
            }

            PullClassification.Superseded -> {
                PullCursorPolicy(
                    cursor = PullCursorDecision.Advance,
                    tally = PullEventTally.Applied,
                    diagnosticOutcome = SyncDiagnosticOutcome.SUPERSEDED,
                    diagnosticReason = SyncDiagnosticReasons.SUPERSEDED,
                    resultReason = SAFE_REASON,
                )
            }

            is PullClassification.SafeSkip -> {
                PullCursorPolicy(
                    cursor = PullCursorDecision.Advance,
                    tally = PullEventTally.Dropped,
                    diagnosticOutcome = SyncDiagnosticOutcome.SKIPPED,
                    diagnosticReason = SyncDiagnosticReasons.SKIPPED,
                    resultReason = SAFE_REASON,
                )
            }

            is PullClassification.TransientFailure -> {
                PullCursorPolicy(
                    cursor = PullCursorDecision.Hold,
                    tally = PullEventTally.Dropped,
                    diagnosticOutcome = SyncDiagnosticOutcome.RETRYING,
                    diagnosticReason = SyncDiagnosticReasons.RETRYABLE_FAILURE,
                    // The consumer's own reason code survives in the result: it is
                    // the only place where the consumer's classification of the
                    // event does.
                    resultReason = classification.reason ?: SyncDiagnosticReasons.RETRYABLE_FAILURE,
                )
            }

            is PullClassification.Unsupported -> {
                PullCursorPolicy(
                    cursor = PullCursorDecision.Hold,
                    tally = PullEventTally.NotCounted,
                    diagnosticOutcome = SyncDiagnosticOutcome.FAILED,
                    diagnosticReason = SyncDiagnosticReasons.UNSUPPORTED,
                    resultReason = classification.reason,
                )
            }

            is PullClassification.Corrupt -> {
                PullCursorPolicy(
                    cursor = PullCursorDecision.Hold,
                    tally = PullEventTally.NotCounted,
                    diagnosticOutcome = SyncDiagnosticOutcome.FAILED,
                    diagnosticReason = SyncDiagnosticReasons.CORRUPT,
                    resultReason = classification.reason,
                )
            }

            PullClassification.ScopeGone -> {
                PullCursorPolicy(
                    cursor = PullCursorDecision.Hold,
                    tally = PullEventTally.NotCounted,
                    diagnosticOutcome = SyncDiagnosticOutcome.FAILED,
                    diagnosticReason = SyncDiagnosticReasons.SCOPE_GONE,
                    resultReason = SyncDiagnosticReasons.SCOPE_GONE,
                )
            }
        }

    /** The reason code of an event the cursor may pass. */
    private const val SAFE_REASON: String = "safe"
}

/**
 * The classification of one apply outcome.
 *
 * The contract's [ApplyOutcome] is the reusable vocabulary of the consumer;
 * the classification is the engine's own fact about the same event. The
 * mapping is one-to-one, so no outcome is duplicated and no outcome is lost.
 */
internal fun ApplyOutcome.classification(): PullClassification =
    when (this) {
        ApplyOutcome.Applied -> PullClassification.Applied
        ApplyOutcome.Superseded -> PullClassification.Superseded
        ApplyOutcome.Skipped -> PullClassification.SafeSkip()
        is ApplyOutcome.RetryableFailure -> PullClassification.TransientFailure(reasonCode)
        is ApplyOutcome.Corrupt -> PullClassification.Corrupt(reasonCode)
        is ApplyOutcome.Unsupported -> PullClassification.Unsupported(reasonCode)
        ApplyOutcome.ScopeGone -> PullClassification.ScopeGone
    }
