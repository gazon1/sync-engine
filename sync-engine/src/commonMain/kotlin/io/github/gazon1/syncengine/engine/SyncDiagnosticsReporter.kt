package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.MonotonicClock
import io.github.gazon1.syncengine.contract.SyncDiagnosticEvent
import io.github.gazon1.syncengine.contract.SyncDiagnosticOutcome
import io.github.gazon1.syncengine.contract.SyncDiagnosticStage
import io.github.gazon1.syncengine.contract.SyncDiagnostics
import kotlinx.coroutines.CancellationException

/**
 * The narrow diagnostics seam the engine stages write to.
 *
 * Every stage owner creates its own reporter, so the events are emitted at the
 * boundaries where the state actually changes instead of being inferred from
 * one outer wrapper. The reporter adds the correlation context of the current
 * cycle, carries the elapsed duration and isolates the observer.
 *
 * The reporter never carries a payload: only the opaque correlation ids, the
 * stage, the typed outcome, the elapsed duration and a stable reason code.
 * Credentials, document payloads, owner/profile identifiers and server
 * responses are never part of an event.
 *
 * An observer that throws an ordinary [Exception] is isolated: the failure is
 * swallowed, so it can neither change the result of the operation
 * nor mask the failure the operation was already reporting. The failure is
 * never reported through the same observer, so an observer can never trigger
 * itself recursively. Fatal [Error]s are not suppressed.
 */
internal class SyncDiagnosticsReporter(
    private val observer: SyncDiagnostics?,
    private val cycleId: String? = null,
    private val monotonicClock: MonotonicClock? = null,
) {
    /**
     * Emits one event. Nothing happens when no observer is registered.
     *
     * [durationNanos] is the elapsed duration of the measured operation. It has
     * to be measured with the monotonic clock; use [elapsedSince] to compute it
     * from a reading taken before the operation.
     */
    fun record(
        stage: SyncDiagnosticStage,
        outcome: SyncDiagnosticOutcome,
        operationId: String? = null,
        reasonCode: String? = null,
        durationNanos: Long? = null,
    ) {
        val target = observer ?: return
        val event =
            SyncDiagnosticEvent(
                cycleId = cycleId,
                operationId = operationId,
                stage = stage,
                outcome = outcome,
                durationNanos = durationNanos,
                reasonCode = reasonCode,
            )
        try {
            target.record(event)
        } catch (ignoredObserverFailure: Exception) {
            // Never report observer failures through the same observer.
        }
    }

    /** Starts diagnostic timing only when there is an observer to receive it. */
    fun startTiming(): Long? = if (observer == null) null else monotonicClock?.nowNanos()

    /**
     * Runs one operation whose ordinary failure is reported as [failureReason].
     * The duration is captured before the observer runs; cancellation is reported
     * and rethrown unchanged, while fatal errors pass through untouched.
     */
    @Suppress("TooGenericExceptionCaught")
    // Adapter failures are intentionally reported and rethrown unchanged.
    suspend fun <T> measure(
        stage: SyncDiagnosticStage,
        operationId: String? = null,
        failureReason: String,
        operation: suspend () -> T,
    ): T {
        val startedAt = startTiming()
        return try {
            val result = operation()
            record(
                stage,
                SyncDiagnosticOutcome.SUCCEEDED,
                operationId = operationId,
                durationNanos = elapsedSince(startedAt),
            )
            result
        } catch (cancellation: CancellationException) {
            record(
                stage,
                SyncDiagnosticOutcome.CANCELLED,
                operationId = operationId,
                reasonCode = SyncDiagnosticReasons.CANCELLED,
                durationNanos = elapsedSince(startedAt),
            )
            throw cancellation
        } catch (failure: Exception) {
            record(
                stage,
                SyncDiagnosticOutcome.FAILED,
                operationId = operationId,
                reasonCode = failureReason,
                durationNanos = elapsedSince(startedAt),
            )
            throw failure
        }
    }

    /**
     * The elapsed monotonic nanoseconds since [startedNanos]. The reading is taken
     * from the monotonic clock only, so a wall-clock jump can never influence it,
     * and the result is never negative.
     */
    fun elapsedSince(startedNanos: Long?): Long? {
        if (observer == null) return null
        val start = startedNanos ?: return null
        val clock = monotonicClock ?: return null
        val elapsed = clock.nowNanos() - start
        return if (elapsed < 0L) 0L else elapsed
    }
}

/**
 * The stable reason codes the engine itself emits.
 *
 * The vocabulary is closed on purpose: a consumer may match a reason code
 * exactly. Reason codes produced by a consumer adapter (the `reasonCode` of a
 * push outcome or of an apply outcome) are consumer-owned and are reported by
 * the adapter itself; the engine reports the classification of the outcome it
 * observed, never the adapter's private text.
 */
internal object SyncDiagnosticReasons {
    const val COALESCED: String = "coalesced"
    const val NO_SCOPE: String = "no-scope"
    const val SCOPE_CHANGED: String = "scope-changed"
    const val SCOPE_GONE: String = "scope-gone"
    const val STALE_LEASE: String = "stale-lease"
    const val NO_LIVE_LEASE: String = "no-live-lease"
    const val CANCELLED: String = "cancelled"
    const val CYCLE_FAILURE: String = "cycle-failure"
    const val NO_PENDING_WORK: String = "no-pending-work"
    const val TRANSPORT_FAILURE: String = "transport-failure"
    const val PROTOCOL_FAILURE_MISSING: String = "protocol-failure:missing-response"
    const val PROTOCOL_FAILURE_UNKNOWN_ID: String = "protocol-failure:unknown-patch-id"
    const val MISSING_RESPONSE: String = "missing-response"
    const val ACCEPTED: String = "accepted"
    const val CONFLICT: String = "conflict"
    const val TERMINAL_REJECTION: String = "terminal-rejection"
    const val RETRYABLE_FAILURE: String = "retryable-failure"
    const val DELIVERY_UNKNOWN: String = "delivery-unknown"
    const val DEAD_LETTER_RETRY_BUDGET: String = "dead-letter:retry-budget-exhausted"
    const val DEAD_LETTER_TERMINAL: String = "dead-letter:terminal-outbound-rejection"
    const val DEAD_LETTER_UNREADABLE: String = "dead-letter:unreadable-inbound"
    const val PULL_FAILURE: String = "pull-failure"
    const val PAGE_INVALID_MORE_WITHOUT_CURSOR: String = "invalid-page:has-more-without-next-cursor"
    const val PAGE_INVALID_NO_PROGRESS: String = "invalid-page:no-cursor-progress"
    const val PAGE_INVALID_EVENTS_WITHOUT_CURSOR: String = "invalid-page:events-without-next-cursor"
    const val PAGE_LIMIT_REACHED: String = "page-limit-reached"
    const val COMMIT_FAILURE: String = "commit-failure"
    const val SETTLEMENT_FAILURE: String = "settlement-failure"
    const val APPLY_FAILURE: String = "apply-failure"
    const val CLAIM_FAILURE: String = "claim-failure"
    const val CLAIM_RELEASE_FAILURE: String = "claim-release-failure"
    const val APPLIED: String = "applied"
    const val SKIPPED: String = "skipped"
    const val SUPERSEDED: String = "superseded"
    const val CORRUPT: String = "corrupt"
    const val UNSUPPORTED: String = "unsupported"

    /** The closed engine-owned vocabulary, kept enumerable for drift tests. */
    val ALL: Set<String> =
        setOf(
            COALESCED,
            NO_SCOPE,
            SCOPE_CHANGED,
            SCOPE_GONE,
            STALE_LEASE,
            NO_LIVE_LEASE,
            CANCELLED,
            CYCLE_FAILURE,
            NO_PENDING_WORK,
            TRANSPORT_FAILURE,
            PROTOCOL_FAILURE_MISSING,
            PROTOCOL_FAILURE_UNKNOWN_ID,
            MISSING_RESPONSE,
            ACCEPTED,
            CONFLICT,
            TERMINAL_REJECTION,
            RETRYABLE_FAILURE,
            DELIVERY_UNKNOWN,
            DEAD_LETTER_RETRY_BUDGET,
            DEAD_LETTER_TERMINAL,
            DEAD_LETTER_UNREADABLE,
            PULL_FAILURE,
            PAGE_INVALID_MORE_WITHOUT_CURSOR,
            PAGE_INVALID_NO_PROGRESS,
            PAGE_INVALID_EVENTS_WITHOUT_CURSOR,
            PAGE_LIMIT_REACHED,
            COMMIT_FAILURE,
            SETTLEMENT_FAILURE,
            APPLY_FAILURE,
            CLAIM_FAILURE,
            CLAIM_RELEASE_FAILURE,
            APPLIED,
            SKIPPED,
            SUPERSEDED,
            CORRUPT,
            UNSUPPORTED,
        )
}
