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
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncScopeLease
import io.github.gazon1.syncengine.contract.SyncStorage
import io.github.gazon1.syncengine.contract.SyncTransport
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
     * The number of events that were applied. It never exceeds [received].
     */
    val applied: Int,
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
 * Apply and commit are separate; there is no page-wide transaction over arbitrary
 * handlers. A crash after apply but before commit replays the same events, so the
 * applier must be idempotent. [SyncEventApplier] applies each event while atomically
 * validating the captured scope incarnation lease in its own transaction; commit
 * validates the same captured lease.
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
                ?: return PullResult(PullStatus.SCOPE_GONE, 0, 0, 0, "no-live-lease")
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
        var received = 0
        var applied = 0
        var pages = 0
        var hasCommittedPage = false
        val cycleStart = monotonicClock?.nowNanos()

        reporter.record(SyncDiagnosticStage.PULL, SyncDiagnosticOutcome.STARTED)
        try {
            while (pages < maxPages) {
                if (!cursorStore.isLeaseCurrent(scope, lease)) {
                    return scopeGone(reporter, received, applied, pages)
                }
                pages++

                val fetched = fetchPage(scope, lease, cursor, reporter)
                when (fetched) {
                    is FetchOutcome.LeaseGone -> {
                        return scopeGone(reporter, received, applied, pages)
                    }

                    is FetchOutcome.Failed -> {
                        return PullResult(
                            if (hasCommittedPage) PullStatus.HELD else PullStatus.FAILED,
                            received,
                            applied,
                            pages,
                            SyncDiagnosticReasons.PULL_FAILURE,
                        )
                    }

                    is FetchOutcome.Page -> {
                        val page = fetched.page
                        if (!cursorStore.isLeaseCurrent(scope, lease)) {
                            return scopeGone(reporter, received, applied, pages)
                        }
                        received += page.events.size

                        val invalidReason = invalidPageReason(page, cursor)
                        if (invalidReason != null) {
                            reporter.record(
                                SyncDiagnosticStage.COMMIT,
                                SyncDiagnosticOutcome.HELD,
                                reasonCode = invalidReason,
                            )
                            return PullResult(
                                PullStatus.HELD,
                                received,
                                applied,
                                pages,
                                invalidReason,
                            )
                        }

                        val stop = applyPage(scope, lease, page.events, reporter) { applied++ }
                        if (stop != null) {
                            return unsafeOutcome(
                                scope,
                                lease,
                                stop,
                                reporter,
                                received,
                                applied,
                                pages,
                            )
                        }

                        val nextCursor = page.nextCursor
                        if (nextCursor != null && nextCursor != cursor) {
                            val committed = commitCursor(checkpoint, nextCursor, reporter)
                            if (!committed) {
                                val stale = !cursorStore.isLeaseCurrent(scope, lease)
                                return PullResult(
                                    if (stale) PullStatus.SCOPE_GONE else PullStatus.HELD,
                                    received,
                                    applied,
                                    pages,
                                    SyncDiagnosticReasons.COMMIT_FAILURE,
                                )
                            }
                            hasCommittedPage = true
                            cursor = nextCursor
                        }

                        if (!page.hasMore) break
                        if (pages == maxPages) {
                            reporter.record(
                                SyncDiagnosticStage.COMMIT,
                                SyncDiagnosticOutcome.HELD,
                                reasonCode = SyncDiagnosticReasons.PAGE_LIMIT_REACHED,
                            )
                            return PullResult(
                                PullStatus.HELD,
                                received,
                                applied,
                                pages,
                                SyncDiagnosticReasons.PAGE_LIMIT_REACHED,
                            )
                        }
                    }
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
        return PullResult(PullStatus.COMMITTED, received, applied, pages)
    }

    private suspend fun scopeGone(
        reporter: SyncDiagnosticsReporter,
        received: Int,
        applied: Int,
        pages: Int,
    ): PullResult {
        reporter.record(
            SyncDiagnosticStage.SCOPE,
            SyncDiagnosticOutcome.FAILED,
            reasonCode = SyncDiagnosticReasons.SCOPE_GONE,
        )
        return PullResult(
            PullStatus.SCOPE_GONE,
            received,
            applied,
            pages,
            SyncDiagnosticReasons.SCOPE_GONE,
        )
    }

    /** The outcome of one page fetch. */
    private sealed interface FetchOutcome {
        data class Page(
            val page: PullPage,
        ) : FetchOutcome

        data object LeaseGone : FetchOutcome

        data object Failed : FetchOutcome
    }

    private suspend fun fetchPage(
        scope: SyncScope,
        lease: SyncScopeLease,
        cursor: SyncCursor?,
        reporter: SyncDiagnosticsReporter,
    ): FetchOutcome {
        val start = monotonicClock?.nowNanos()
        val page: PullPage =
            try {
                transport.pull(cursor, pageLimit, lease)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                if (!cursorStore.isLeaseCurrent(scope, lease)) {
                    return FetchOutcome.LeaseGone
                }
                reporter.record(
                    SyncDiagnosticStage.PULL,
                    SyncDiagnosticOutcome.FAILED,
                    reasonCode = SyncDiagnosticReasons.PULL_FAILURE,
                    durationNanos = reporter.elapsedSince(start),
                )
                return FetchOutcome.Failed
            }
        reporter.record(
            SyncDiagnosticStage.PULL,
            SyncDiagnosticOutcome.SUCCEEDED,
            durationNanos = reporter.elapsedSince(start),
        )
        return FetchOutcome.Page(page)
    }

    private fun invalidPageReason(
        page: PullPage,
        cursor: SyncCursor?,
    ): String? {
        if (page.hasMore) {
            if (page.nextCursor == null) {
                return SyncDiagnosticReasons.PAGE_INVALID_MORE_WITHOUT_CURSOR
            }
            if (page.nextCursor == cursor) return SyncDiagnosticReasons.PAGE_INVALID_NO_PROGRESS
        }
        if (page.events.isNotEmpty()) {
            if (page.nextCursor ==
                null
            ) {
                return SyncDiagnosticReasons.PAGE_INVALID_EVENTS_WITHOUT_CURSOR
            }
            if (page.nextCursor == cursor) return SyncDiagnosticReasons.PAGE_INVALID_NO_PROGRESS
        }
        return null
    }

    /** The first event that could not be safely applied, paired with its outcome. */
    private data class UnsafeStop(
        val event: SyncEvent,
        val outcome: ApplyOutcome,
    )

    /**
     * Applies [events] in order. Returns the first unsafe event/outcome, or null when
     * every event is Applied/Skipped/Superseded. [onSafe] is invoked for each safe event.
     */
    private suspend fun applyPage(
        scope: SyncScope,
        lease: SyncScopeLease,
        events: List<SyncEvent>,
        reporter: SyncDiagnosticsReporter,
        onSafe: () -> Unit,
    ): UnsafeStop? {
        for (event in events) {
            val outcome = applier.apply(scope, lease, event)
            reporter.record(
                SyncDiagnosticStage.APPLY,
                outcomeOf(outcome),
                operationId = event.eventId,
                reasonCode = diagnosticReasonOf(outcome),
            )
            when (outcome) {
                ApplyOutcome.Applied,
                ApplyOutcome.Skipped,
                ApplyOutcome.Superseded,
                -> onSafe()

                ApplyOutcome.ScopeGone,
                is ApplyOutcome.RetryableFailure,
                is ApplyOutcome.Corrupt,
                is ApplyOutcome.Unsupported,
                -> return UnsafeStop(event, outcome)
            }
        }
        return null
    }

    private suspend fun unsafeOutcome(
        scope: SyncScope,
        lease: SyncScopeLease,
        stop: UnsafeStop,
        reporter: SyncDiagnosticsReporter,
        received: Int,
        applied: Int,
        pages: Int,
    ): PullResult {
        val unsafe = stop.outcome
        // Unsafe event: cursor holds at the last committed checkpoint. The safe
        // events earlier in this page were applied but not committed; they replay
        // idempotently on the next pull.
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
                return scopeGone(reporter, received, applied, pages)
            }
        }
        val status =
            if (unsafe is ApplyOutcome.ScopeGone) {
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
                    reasonCode = diagnosticReasonOf(unsafe),
                )
                PullStatus.HELD
            }
        return PullResult(status, received, applied, pages, reasonOf(unsafe))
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

    private fun outcomeOf(outcome: ApplyOutcome): SyncDiagnosticOutcome =
        when (outcome) {
            ApplyOutcome.Applied -> SyncDiagnosticOutcome.SUCCEEDED
            ApplyOutcome.Skipped -> SyncDiagnosticOutcome.SKIPPED
            ApplyOutcome.Superseded -> SyncDiagnosticOutcome.SUPERSEDED
            is ApplyOutcome.RetryableFailure -> SyncDiagnosticOutcome.RETRYING
            is ApplyOutcome.Corrupt -> SyncDiagnosticOutcome.FAILED
            is ApplyOutcome.Unsupported -> SyncDiagnosticOutcome.FAILED
            ApplyOutcome.ScopeGone -> SyncDiagnosticOutcome.FAILED
        }

    /**
     * The reason code of the pull result. The adapter's own reason code is kept
     * for an unsafe event outcome, because it is the only place where the
     * consumer's classification of the event survives.
     */
    private fun reasonOf(outcome: ApplyOutcome): String =
        when (outcome) {
            is ApplyOutcome.RetryableFailure -> outcome.reasonCode

            is ApplyOutcome.Corrupt -> outcome.reasonCode

            is ApplyOutcome.Unsupported -> outcome.reasonCode

            ApplyOutcome.ScopeGone -> SyncDiagnosticReasons.SCOPE_GONE

            ApplyOutcome.Applied,
            ApplyOutcome.Skipped,
            ApplyOutcome.Superseded,
            -> "safe"
        }

    /**
     * The stable engine reason code of an apply outcome. The adapter's own text
     * is never part of a diagnostics event.
     */
    private fun diagnosticReasonOf(outcome: ApplyOutcome): String =
        when (outcome) {
            is ApplyOutcome.RetryableFailure -> SyncDiagnosticReasons.RETRYABLE_FAILURE
            is ApplyOutcome.Corrupt -> SyncDiagnosticReasons.CORRUPT
            is ApplyOutcome.Unsupported -> SyncDiagnosticReasons.UNSUPPORTED
            ApplyOutcome.ScopeGone -> SyncDiagnosticReasons.SCOPE_GONE
            ApplyOutcome.Applied -> SyncDiagnosticReasons.APPLIED
            ApplyOutcome.Skipped -> SyncDiagnosticReasons.SKIPPED
            ApplyOutcome.Superseded -> SyncDiagnosticReasons.SUPERSEDED
        }
}

internal suspend fun SyncCursorStore.captureLease(scope: SyncScope): SyncScopeLease? =
    capture(scope)?.lease

internal suspend fun SyncCursorStore.isLeaseCurrent(
    scope: SyncScope,
    lease: SyncScopeLease,
): Boolean = captureLease(scope) == lease
