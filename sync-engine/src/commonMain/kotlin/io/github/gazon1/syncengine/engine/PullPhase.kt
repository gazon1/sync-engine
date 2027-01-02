package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.ApplyOutcome
import io.github.gazon1.syncengine.contract.CursorCheckpoint
import io.github.gazon1.syncengine.contract.DeadLetterKind
import io.github.gazon1.syncengine.contract.MonotonicClock
import io.github.gazon1.syncengine.contract.PullPage
import io.github.gazon1.syncengine.contract.SyncCursor
import io.github.gazon1.syncengine.contract.SyncCursorStore
import io.github.gazon1.syncengine.contract.SyncDeadLetterRecord
import io.github.gazon1.syncengine.contract.SyncDiagnosticOutcome
import io.github.gazon1.syncengine.contract.SyncDiagnosticStage
import io.github.gazon1.syncengine.contract.SyncDiagnostics
import io.github.gazon1.syncengine.contract.SyncEvent
import io.github.gazon1.syncengine.contract.SyncEventApplier
import io.github.gazon1.syncengine.contract.SyncEventKind
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncScopeLease
import io.github.gazon1.syncengine.contract.SyncShadowConfirmation
import io.github.gazon1.syncengine.contract.SyncShadowConfirmationOutcome
import io.github.gazon1.syncengine.contract.SyncStorage
import io.github.gazon1.syncengine.contract.SyncTransport
import io.github.gazon1.syncengine.contract.SyncValue
import io.github.gazon1.syncengine.contract.WallClock
import kotlinx.coroutines.CancellationException

/** Maximum pull pages per cycle to avoid an unbounded loop on a busy feed. */
public const val DEFAULT_PULL_PAGE_LIMIT: Int = 100

/** Outcome status of a pull phase. */
public enum class PullStatus {
    /**
     * Every processed event was safe and the cycle completed; an empty terminal
     * page without cursor progress may complete without writing the cursor.
     */
    COMMITTED,

    /**
     * The cursor was held at the last safe checkpoint; a page was invalid
     * (including null/non-advancing cursor progress), an event outcome was
     * unsafe, the page limit was reached with more pages remaining, a commit
     * failed while the lease remained current, or a fetch failed after at least
     * one page had already been committed in this cycle.
     */
    HELD,

    /** The scope/lease is gone (deleted/recreated or switched); no apply or commit is allowed. */
    SCOPE_GONE,

    /** The fetch failed before any commit; the cursor did not advance. */
    FAILED,
}

/** Result of one pull phase run. */
public data class PullResult(
    /** The terminal state of the pull. */
    val status: PullStatus,
    /** The number of events the server delivered. */
    val received: Int,
    /**
     * The number of events whose change is in the local state: the events that
     * were applied and the events that were superseded by a newer local
     * version. It never exceeds [received].
     */
    val applied: Int,
    /**
     * The number of events that were not applied: the events that were
     * deliberately skipped and the events that failed transiently. The feed
     * does not stop for a skipped event, and a transient failure holds the
     * cursor.
     */
    val dropped: Int,
    /** The number of pages the phase fetched. */
    val pages: Int,
    /**
     * A stable, non-sensitive code of the outcome, or null when the status
     * needs no further explanation.
     */
    val reasonCode: String? = null,
)

/**
 * Transport-independent pull phase: fetch a bounded page, validate/apply events in
 * server order through [SyncEventApplier], and commit the cursor only after every event
 * covered by the proposed cursor has a safe outcome.
 *
 * The loop keeps the fetch, pure page validation, ordered application, shadow
 * confirmation and cursor commit together so their ordering is visible here.
 * One exhaustive mapping from the effective [ApplyOutcome] decides cursor
 * progress, tally, diagnostics and a held result's reason.
 *
 * Apply and commit are separate; there is no page-wide transaction over arbitrary
 * handlers. A crash after apply but before commit replays the same events, so the
 * applier must be idempotent. [SyncEventApplier] applies each event while atomically
 * validating the captured scope incarnation lease in its own transaction; commit
 * validates the same captured lease.
 *
 * The confirmed shadow state follows the server: after an event was applied
 * or superseded, the phase asks the storage to confirm the state the server
 * holds for that document, so that the next outbound diff is taken against the
 * server's state and not against a stale one. The confirmation is a separate
 * durable operation: a crash between the apply and the confirmation replays
 * the event and confirms it again, and the confirmation is idempotent. A
 * superseded event confirms as well, because the redelivery of an event that
 * was already applied is exactly the case in which the confirmation was lost.
 * A deleted event and an event without a document confirm nothing, and so does
 * a deliberately skipped event.
 *
 * Cursor handling: the request cursor is null only when the adapter has no stored
 * cursor (the adapter's authoritative initial position, never an error). A page's
 * `nextCursor` is null only when the page advances nothing; `hasMore == true` or a
 * page with events requires an advancing cursor, and a null or repeated cursor in
 * those cases holds the cursor instead of re-requesting the same page. Reaching the
 * page bound with more pages remaining holds the safely committed prefix and is
 * never reported as a committed cycle.
 *
 * Diagnostics: the phase emits its own typed events at the boundaries it owns
 * (fetch, apply, cursor commit, cursor hold, scope loss). The events carry the
 * correlation id of the cycle, the id of the event they are about and a stable
 * reason code; they never carry a payload, a credential or an owner identifier.
 * [diagnostics] is optional: without an observer the phase behaves exactly the
 * same, only without the events.
 */
public class PullPhase(
    private val transport: SyncTransport,
    private val cursorStore: SyncCursorStore,
    private val applier: SyncEventApplier,
    private val storage: SyncStorage,
    private val wallClock: WallClock,
    private val diagnostics: SyncDiagnostics? = null,
    private val monotonicClock: MonotonicClock? = null,
    private val pageLimit: Int = DEFAULT_PULL_PAGE_LIMIT,
    private val maxPages: Int = 100,
) {
    init {
        require(pageLimit > 0) { "pageLimit must be positive: $pageLimit" }
        require(maxPages > 0) { "maxPages must be positive: $maxPages" }
    }

    /**
     * Runs one pull cycle for [scope]. The lease is the captured checkpoint lease;
     * [externalLease] is not required because the checkpoint carries the live lease.
     *
     * [cycleId] correlates the emitted diagnostics events with the other stages of
     * the same cycle. It is optional: a standalone phase run has no cycle
     * identity and emits events without one.
     */
    public suspend fun run(
        scope: SyncScope,
        cycleId: String? = null,
    ): PullResult {
        val checkpoint =
            captureCheckpoint(scope)
                ?: return PullResult(
                    PullStatus.SCOPE_GONE,
                    0,
                    0,
                    0,
                    0,
                    SyncDiagnosticReasons.NO_LIVE_LEASE,
                )
        return run(scope, checkpoint, cycleId)
    }

    internal suspend fun captureCheckpoint(scope: SyncScope): CursorCheckpoint? =
        cursorStore.capture(scope)

    internal suspend fun run(
        scope: SyncScope,
        checkpoint: CursorCheckpoint,
        cycleId: String? = null,
    ): PullResult {
        val lease: SyncScopeLease = checkpoint.lease
        val reporter = SyncDiagnosticsReporter(diagnostics, cycleId, monotonicClock)
        var cursor: SyncCursor? = checkpoint.cursor
        var progress = PullProgress()
        val cycleStart = monotonicClock?.nowNanos()

        reporter.record(SyncDiagnosticStage.PULL, SyncDiagnosticOutcome.STARTED)
        try {
            while (progress.pages < maxPages) {
                if (!cursorStore.isLeaseCurrent(scope, lease)) {
                    return scopeGone(reporter, progress)
                }
                progress = progress.copy(pages = progress.pages + 1)

                val page =
                    try {
                        transport.pull(cursor, pageLimit, lease)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (_: Exception) {
                        // Only the captured lease decides whether the scope is gone.
                        if (!cursorStore.isLeaseCurrent(scope, lease)) {
                            return scopeGone(reporter, progress)
                        }
                        return progress.result(
                            if (progress.committed) PullStatus.HELD else PullStatus.FAILED,
                            SyncDiagnosticReasons.PULL_FAILURE,
                        )
                    }
                if (!cursorStore.isLeaseCurrent(scope, lease)) {
                    return scopeGone(reporter, progress)
                }
                progress = progress.copy(received = progress.received + page.events.size)

                val violation = pageViolation(page, cursor)
                if (violation != null) {
                    reporter.record(
                        SyncDiagnosticStage.COMMIT,
                        SyncDiagnosticOutcome.HELD,
                        reasonCode = violation,
                    )
                    return progress.result(PullStatus.HELD, violation)
                }

                val outcome = applyPage(scope, lease, page.events, reporter)
                progress =
                    progress.copy(
                        applied = progress.applied + outcome.applied,
                        dropped = progress.dropped + outcome.dropped,
                    )
                outcome.stop?.let { return unsafeOutcome(scope, lease, it, reporter, progress) }

                val nextCursor = page.nextCursor
                if (nextCursor != null && nextCursor != cursor) {
                    val committed = commitCursor(checkpoint, nextCursor, reporter)
                    if (!committed) {
                        val stale = !cursorStore.isLeaseCurrent(scope, lease)
                        return progress.result(
                            if (stale) PullStatus.SCOPE_GONE else PullStatus.HELD,
                            SyncDiagnosticReasons.COMMIT_FAILURE,
                        )
                    }
                    progress = progress.copy(committed = true)
                    cursor = nextCursor
                }

                if (!page.hasMore) break
                if (progress.pages == maxPages) {
                    reporter.record(
                        SyncDiagnosticStage.COMMIT,
                        SyncDiagnosticOutcome.HELD,
                        reasonCode = SyncDiagnosticReasons.PAGE_LIMIT_REACHED,
                    )
                    return progress.result(
                        PullStatus.HELD,
                        SyncDiagnosticReasons.PAGE_LIMIT_REACHED,
                    )
                }
            }
        } catch (cancellation: CancellationException) {
            reporter.record(
                SyncDiagnosticStage.PULL,
                SyncDiagnosticOutcome.CANCELLED,
                reasonCode = SyncDiagnosticReasons.CANCELLED,
            )
            throw cancellation
        }

        reporter.record(
            SyncDiagnosticStage.PULL,
            SyncDiagnosticOutcome.SUCCEEDED,
            durationNanos = reporter.elapsedSince(cycleStart),
        )
        return progress.result(PullStatus.COMMITTED, null)
    }

    /**
     * What the pull has done so far.
     *
     * The progress is the one representation of the counts of a run: it is
     * carried through the stages of the pull and turned into the result at the
     * end, so no stage has to pass four counters around.
     */
    private data class PullProgress(
        /** The number of events the server delivered. */
        val received: Int = 0,
        /** The number of events whose change is in the local state. */
        val applied: Int = 0,
        /** The number of events that were not applied. */
        val dropped: Int = 0,
        /** The number of pages the phase fetched. */
        val pages: Int = 0,
        /** Whether a page of this run was committed already. */
        val committed: Boolean = false,
    ) {
        /** The result of the run in its current state. */
        fun result(
            status: PullStatus,
            reasonCode: String?,
        ): PullResult = PullResult(status, received, applied, dropped, pages, reasonCode)
    }

    private suspend fun scopeGone(
        reporter: SyncDiagnosticsReporter,
        progress: PullProgress,
    ): PullResult {
        reporter.record(
            SyncDiagnosticStage.SCOPE,
            SyncDiagnosticOutcome.FAILED,
            reasonCode = SyncDiagnosticReasons.SCOPE_GONE,
        )
        return progress.result(PullStatus.SCOPE_GONE, SyncDiagnosticReasons.SCOPE_GONE)
    }

    /** The event that stopped the page, with the one decision already made for it. */
    private data class UnsafeStop(
        val event: SyncEvent,
        val outcome: ApplyOutcome,
        val decision: PullEventDecision,
    )

    /** What one page of events cost, and where the page stopped. */
    private data class PageOutcome(
        val applied: Int,
        val dropped: Int,
        val stop: UnsafeStop?,
    )

    /**
     * Applies [events] in order. Returns the counts of the page and the first
     * unsafe event, or null when every event of the page was safe.
     *
     * The events behind an unsafe event are never applied: the page stops at
     * the first event that could not be dealt with, so no event is applied
     * behind a hole.
     */
    private suspend fun applyPage(
        scope: SyncScope,
        lease: SyncScopeLease,
        events: List<SyncEvent>,
        reporter: SyncDiagnosticsReporter,
    ): PageOutcome {
        var applied = 0
        var dropped = 0
        for (event in events) {
            val outcome = applier.apply(scope, lease, event)
            val effective = confirmIfNeeded(scope, lease, event, outcome)
            val decision = effective.pullDecision()
            if (decision.applied) applied++
            if (decision.dropped) dropped++
            reporter.record(
                SyncDiagnosticStage.APPLY,
                decision.diagnosticOutcome,
                operationId = event.eventId,
                reasonCode = decision.diagnosticReason,
            )
            if (!decision.advancesCursor) {
                return PageOutcome(applied, dropped, UnsafeStop(event, effective, decision))
            }
        }
        return PageOutcome(applied, dropped, null)
    }

    /**
     * The effective outcome of one applied event.
     *
     * An applied event also refreshes the confirmed shadow state, and so does
     * a superseded one: the state of a superseded event is already in the
     * local state, and the confirmed state of the server has to follow it. The
     * refresh can fail in exactly one way that matters here: the scope is
     * gone. A scope that is gone is a scope that cannot hold anything, so the
     * effective outcome becomes [ApplyOutcome.ScopeGone] and the pull stops
     * without committing.
     */
    private suspend fun confirmIfNeeded(
        scope: SyncScope,
        lease: SyncScopeLease,
        event: SyncEvent,
        outcome: ApplyOutcome,
    ): ApplyOutcome {
        if (outcome != ApplyOutcome.Applied && outcome != ApplyOutcome.Superseded) {
            // A safe skip is not a confirmation: the consumer deliberately did
            // not apply the event, so there is no local state to confirm.
            return outcome
        }
        return when (confirmShadow(scope, lease, event)) {
            // The confirmed state follows the server, or the shadow already
            // held a newer confirmed version and was left alone. Either way the
            // event was applied and the cursor may pass it.
            null,
            SyncShadowConfirmationOutcome.Confirmed,
            SyncShadowConfirmationOutcome.Superseded,
            -> outcome

            SyncShadowConfirmationOutcome.ScopeGone -> ApplyOutcome.ScopeGone
        }
    }

    /**
     * Confirms the state the server holds for the document of [event].
     *
     * A deleted event and an event without a document confirm nothing: a
     * deletion must not create a confirmed document shadow.
     */
    private suspend fun confirmShadow(
        scope: SyncScope,
        lease: SyncScopeLease,
        event: SyncEvent,
    ): SyncShadowConfirmationOutcome? {
        val fields = confirmedFieldsOf(event) ?: return null
        return storage.confirmPulledDocument(
            scope = scope,
            confirmation =
                SyncShadowConfirmation(
                    documentType = event.documentType,
                    documentId = event.documentId,
                    confirmedVersion = event.version,
                    confirmedFields = fields,
                ),
            lease = lease,
        )
    }

    /**
     * The confirmed field state of an event, or null when the event carries no
     * document to confirm.
     */
    private fun confirmedFieldsOf(event: SyncEvent): Map<String, SyncValue>? {
        if (event.kind == SyncEventKind.DELETED) return null
        val document = event.payload as? SyncValue.ObjectValue ?: return null
        return document.fields
    }

    private suspend fun unsafeOutcome(
        scope: SyncScope,
        lease: SyncScopeLease,
        stop: UnsafeStop,
        reporter: SyncDiagnosticsReporter,
        progress: PullProgress,
    ): PullResult {
        val unsafe = stop.outcome
        val decision = stop.decision
        // Unsafe event: the cursor holds at the last safe checkpoint. The safe
        // events earlier in this page were applied but not committed; they
        // replay idempotently on the next pull.
        if (unsafe is ApplyOutcome.Corrupt) {
            val shelved =
                storage.shelve(
                    scope,
                    SyncDeadLetterRecord(
                        scope = scope,
                        operationId = stop.event.eventId,
                        kind = DeadLetterKind.UNREADABLE_INBOUND,
                        reasonCode = unsafe.reasonCode,
                        createdAtEpochMillis = wallClock.nowEpochMillis(),
                        documentType = stop.event.documentType,
                        documentId = stop.event.documentId,
                        attempts = 1,
                        payload = stop.event.payload,
                        documentVersion = stop.event.version,
                    ),
                    lease,
                )
            reporter.record(
                SyncDiagnosticStage.APPLY,
                SyncDiagnosticOutcome.FAILED,
                operationId = stop.event.eventId,
                reasonCode = SyncDiagnosticReasons.DEAD_LETTER_UNREADABLE,
            )
            if (!shelved) {
                return scopeGone(reporter, progress)
            }
        }
        val status =
            if (unsafe == ApplyOutcome.ScopeGone) {
                reporter.record(
                    SyncDiagnosticStage.SCOPE,
                    SyncDiagnosticOutcome.FAILED,
                    reasonCode = SyncDiagnosticReasons.SCOPE_GONE,
                )
                PullStatus.SCOPE_GONE
            } else {
                reporter.record(
                    SyncDiagnosticStage.COMMIT,
                    SyncDiagnosticOutcome.HELD,
                    reasonCode = decision.diagnosticReason,
                )
                PullStatus.HELD
            }
        return progress.result(status, decision.resultReason)
    }

    private suspend fun commitCursor(
        checkpoint: CursorCheckpoint,
        nextCursor: SyncCursor,
        reporter: SyncDiagnosticsReporter,
    ): Boolean {
        val start = monotonicClock?.nowNanos()
        return try {
            // Conditional commit against the same captured lease. Reusing the
            // original checkpoint means a scope deletion/recreation mid-cycle
            // makes the lease stale and the commit is rejected by the store.
            cursorStore.commit(checkpoint, nextCursor)
            reporter.record(
                SyncDiagnosticStage.COMMIT,
                SyncDiagnosticOutcome.SUCCEEDED,
                durationNanos = reporter.elapsedSince(start),
            )
            true
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            // Commit did not land. Events are applied; the cursor is not advanced,
            // so a later cycle replays idempotently. Only the store's lease check
            // decides whether the scope is gone.
            reporter.record(
                SyncDiagnosticStage.COMMIT,
                SyncDiagnosticOutcome.FAILED,
                reasonCode = SyncDiagnosticReasons.COMMIT_FAILURE,
                durationNanos = reporter.elapsedSince(start),
            )
            false
        }
    }
}

internal suspend fun SyncCursorStore.captureLease(scope: SyncScope): SyncScopeLease? =
    capture(scope)?.lease

internal suspend fun SyncCursorStore.isLeaseCurrent(
    scope: SyncScope,
    lease: SyncScopeLease,
): Boolean = captureLease(scope) == lease

/** One exhaustive mapping from the effective applier outcome to pull behavior. */
private data class PullEventDecision(
    val advancesCursor: Boolean,
    val applied: Boolean,
    val dropped: Boolean,
    val diagnosticOutcome: SyncDiagnosticOutcome,
    val diagnosticReason: String,
    val resultReason: String?,
)

private fun ApplyOutcome.pullDecision(): PullEventDecision =
    when (this) {
        ApplyOutcome.Applied -> {
            PullEventDecision(
                true,
                true,
                false,
                SyncDiagnosticOutcome.SUCCEEDED,
                SyncDiagnosticReasons.APPLIED,
                null,
            )
        }

        ApplyOutcome.Superseded -> {
            PullEventDecision(
                true,
                true,
                false,
                SyncDiagnosticOutcome.SUPERSEDED,
                SyncDiagnosticReasons.SUPERSEDED,
                null,
            )
        }

        ApplyOutcome.Skipped -> {
            PullEventDecision(
                true,
                false,
                true,
                SyncDiagnosticOutcome.SKIPPED,
                SyncDiagnosticReasons.SKIPPED,
                null,
            )
        }

        is ApplyOutcome.RetryableFailure -> {
            PullEventDecision(
                false,
                false,
                true,
                SyncDiagnosticOutcome.RETRYING,
                SyncDiagnosticReasons.RETRYABLE_FAILURE,
                reasonCode,
            )
        }

        is ApplyOutcome.Unsupported -> {
            PullEventDecision(
                false,
                false,
                false,
                SyncDiagnosticOutcome.FAILED,
                SyncDiagnosticReasons.UNSUPPORTED,
                reasonCode,
            )
        }

        is ApplyOutcome.Corrupt -> {
            PullEventDecision(
                false,
                false,
                false,
                SyncDiagnosticOutcome.FAILED,
                SyncDiagnosticReasons.CORRUPT,
                reasonCode,
            )
        }

        ApplyOutcome.ScopeGone -> {
            PullEventDecision(
                false,
                false,
                false,
                SyncDiagnosticOutcome.FAILED,
                SyncDiagnosticReasons.SCOPE_GONE,
                SyncDiagnosticReasons.SCOPE_GONE,
            )
        }
    }

/** Pure protocol validation: invalid positions must be rejected before any event is applied. */
private fun pageViolation(
    page: PullPage,
    requested: SyncCursor?,
): String? {
    if (page.events.isEmpty() && !page.hasMore) return null
    if (page.nextCursor == null) {
        return if (page.events.isNotEmpty()) {
            SyncDiagnosticReasons.PAGE_INVALID_EVENTS_WITHOUT_CURSOR
        } else {
            SyncDiagnosticReasons.PAGE_INVALID_MORE_WITHOUT_CURSOR
        }
    }
    return if (page.nextCursor ==
        requested
    ) {
        SyncDiagnosticReasons.PAGE_INVALID_NO_PROGRESS
    } else {
        null
    }
}
