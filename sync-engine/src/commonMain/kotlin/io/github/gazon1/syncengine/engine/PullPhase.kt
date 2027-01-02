package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.ApplyOutcome
import io.github.gazon1.syncengine.contract.CursorCheckpoint
import io.github.gazon1.syncengine.contract.DeadLetterKind
import io.github.gazon1.syncengine.contract.MonotonicClock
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
 * The cycle is a pipeline of small stages, each of them separately testable:
 * the fetch ([PullPageFetcher]), the validation of the page
 * ([PullPageValidator]), the pagination arithmetic ([PullPagination]) and the
 * apply of the events. What the cursor does with the outcome of an event is
 * not decided by the loop but by the cursor-policy table
 * ([PullCursorPolicyTable]): the loop classifies an event, asks the table what
 * to do and does what the table says. A classification without a policy does
 * not compile.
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
    /**
     * The fetch stage. It reads the same page limit as the phase, so the page
     * the pull applies is the page the pagination policy was asked about.
     */
    private val pageFetcher = PullPageFetcher(transport, pageLimit)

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
                ?: return PullResult(PullStatus.SCOPE_GONE, 0, 0, 0, 0, "no-live-lease")
        return run(scope, checkpoint, cycleId)
    }

    internal suspend fun captureCheckpoint(scope: SyncScope): CursorCheckpoint? =
        cursorStore.capture(scope)

    @Suppress("LongMethod", "NestedBlockDepth")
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
        var dropped = 0
        var pages = 0
        var hasCommittedPage = false
        var terminalOutcome = SyncDiagnosticOutcome.FAILED
        var terminalReason: String? = SyncDiagnosticReasons.PULL_FAILURE

        reporter.record(SyncDiagnosticStage.PULL, SyncDiagnosticOutcome.STARTED)
        val cycleStart = monotonicClock?.nowNanos()
        try {
            while (pages < maxPages) {
                if (!cursorStore.isLeaseCurrent(scope, lease)) {
                    terminalReason = SyncDiagnosticReasons.SCOPE_GONE
                    return scopeGone(reporter, received, applied, dropped, pages)
                }
                pages++

                val fetchStart = monotonicClock?.nowNanos()
                val fetched =
                    try {
                        pageFetcher.fetch(cursor, lease)
                    } catch (cancellation: CancellationException) {
                        reporter.record(
                            SyncDiagnosticStage.FETCH,
                            SyncDiagnosticOutcome.CANCELLED,
                            reasonCode = SyncDiagnosticReasons.CANCELLED,
                            durationNanos = reporter.elapsedSince(fetchStart),
                        )
                        throw cancellation
                    }
                when (fetched) {
                    is PullFetchResult.Failed -> {
                        reporter.record(
                            SyncDiagnosticStage.FETCH,
                            SyncDiagnosticOutcome.FAILED,
                            reasonCode = SyncDiagnosticReasons.PULL_FAILURE,
                            durationNanos = reporter.elapsedSince(fetchStart),
                        )
                        // Only the captured lease decides whether the scope is
                        // gone: the exception text of the transport says
                        // nothing about the life of the scope.
                        if (!cursorStore.isLeaseCurrent(scope, lease)) {
                            terminalReason = SyncDiagnosticReasons.SCOPE_GONE
                            return scopeGone(reporter, received, applied, dropped, pages)
                        }
                        terminalOutcome =
                            if (hasCommittedPage) {
                                SyncDiagnosticOutcome.HELD
                            } else {
                                SyncDiagnosticOutcome.FAILED
                            }
                        terminalReason = SyncDiagnosticReasons.PULL_FAILURE
                        return PullResult(
                            if (hasCommittedPage) PullStatus.HELD else PullStatus.FAILED,
                            received,
                            applied,
                            dropped,
                            pages,
                            SyncDiagnosticReasons.PULL_FAILURE,
                        )
                    }

                    is PullFetchResult.Page -> {
                        val page = fetched.page
                        reporter.record(
                            SyncDiagnosticStage.FETCH,
                            SyncDiagnosticOutcome.SUCCEEDED,
                            durationNanos = reporter.elapsedSince(fetchStart),
                        )
                        if (!cursorStore.isLeaseCurrent(scope, lease)) {
                            terminalReason = SyncDiagnosticReasons.SCOPE_GONE
                            return scopeGone(reporter, received, applied, dropped, pages)
                        }
                        received += page.events.size

                        val validateStart = monotonicClock?.nowNanos()
                        val validation = PullPageValidator.validate(page, cursor)
                        if (validation.violation != null) {
                            reporter.record(
                                SyncDiagnosticStage.VALIDATE,
                                SyncDiagnosticOutcome.FAILED,
                                reasonCode = validation.violation,
                                durationNanos = reporter.elapsedSince(validateStart),
                            )
                            terminalOutcome = SyncDiagnosticOutcome.HELD
                            terminalReason = validation.violation
                            return PullResult(
                                PullStatus.HELD,
                                received,
                                applied,
                                dropped,
                                pages,
                                validation.violation,
                            )
                        }
                        reporter.record(
                            SyncDiagnosticStage.VALIDATE,
                            SyncDiagnosticOutcome.SUCCEEDED,
                            durationNanos = reporter.elapsedSince(validateStart),
                        )

                        val outcome = applyPage(scope, lease, validation.readable, reporter)
                        applied += outcome.applied
                        dropped += outcome.dropped
                        if (outcome.stop != null) {
                            terminalOutcome =
                                if (outcome.stop.classification is PullClassification.ScopeGone) {
                                    SyncDiagnosticOutcome.FAILED
                                } else {
                                    SyncDiagnosticOutcome.HELD
                                }
                            terminalReason = diagnosticReasonOf(outcome.stop.classification)
                            val unsafeResult =
                                unsafeOutcome(
                                    scope,
                                    lease,
                                    outcome.stop,
                                    reporter,
                                    received,
                                    applied,
                                    dropped,
                                    pages,
                                )
                            if (unsafeResult.status == PullStatus.SCOPE_GONE) {
                                terminalReason = SyncDiagnosticReasons.SCOPE_GONE
                            }
                            return unsafeResult
                        }

                        val nextCursor = page.nextCursor
                        if (PullPagination.hasProgress(nextCursor, cursor)) {
                            val committed = commitCursor(checkpoint, nextCursor!!, reporter)
                            if (!committed) {
                                val stale = !cursorStore.isLeaseCurrent(scope, lease)
                                terminalOutcome =
                                    if (stale) {
                                        SyncDiagnosticOutcome.FAILED
                                    } else {
                                        SyncDiagnosticOutcome.HELD
                                    }
                                terminalReason =
                                    if (stale) {
                                        SyncDiagnosticReasons.SCOPE_GONE
                                    } else {
                                        SyncDiagnosticReasons.COMMIT_FAILURE
                                    }
                                return PullResult(
                                    if (stale) PullStatus.SCOPE_GONE else PullStatus.HELD,
                                    received,
                                    applied,
                                    dropped,
                                    pages,
                                    SyncDiagnosticReasons.COMMIT_FAILURE,
                                )
                            }
                            hasCommittedPage = true
                            cursor = nextCursor
                        }

                        if (!page.hasMore) break
                        if (pages == maxPages) {
                            terminalOutcome = SyncDiagnosticOutcome.HELD
                            terminalReason = SyncDiagnosticReasons.PAGE_LIMIT_REACHED
                            return PullResult(
                                PullStatus.HELD,
                                received,
                                applied,
                                dropped,
                                pages,
                                SyncDiagnosticReasons.PAGE_LIMIT_REACHED,
                            )
                        }
                    }
                }
            }
            terminalOutcome = SyncDiagnosticOutcome.SUCCEEDED
            terminalReason = null
        } catch (cancellation: CancellationException) {
            terminalOutcome = SyncDiagnosticOutcome.CANCELLED
            terminalReason = SyncDiagnosticReasons.CANCELLED
            throw cancellation
        } finally {
            reporter.record(
                SyncDiagnosticStage.PULL,
                terminalOutcome,
                reasonCode = terminalReason,
                durationNanos = reporter.elapsedSince(cycleStart),
            )
        }

        return PullResult(PullStatus.COMMITTED, received, applied, dropped, pages)
    }

    private suspend fun scopeGone(
        reporter: SyncDiagnosticsReporter,
        received: Int,
        applied: Int,
        dropped: Int,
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
            dropped,
            pages,
            SyncDiagnosticReasons.SCOPE_GONE,
        )
    }

    /** The first event that could not be safely applied, paired with its classification. */
    private data class UnsafeStop(
        val event: SyncEvent,
        val classification: PullClassification,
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
    @Suppress("TooGenericExceptionCaught")
    private suspend fun applyPage(
        scope: SyncScope,
        lease: SyncScopeLease,
        events: List<SyncEvent>,
        reporter: SyncDiagnosticsReporter,
    ): PageOutcome {
        var applied = 0
        var dropped = 0
        for (event in events) {
            val applyStart = monotonicClock?.nowNanos()
            val classification =
                try {
                    classify(scope, lease, event, applier.apply(scope, lease, event))
                } catch (throwable: Exception) {
                    reporter.record(
                        SyncDiagnosticStage.APPLY,
                        if (throwable is CancellationException) {
                            SyncDiagnosticOutcome.CANCELLED
                        } else {
                            SyncDiagnosticOutcome.FAILED
                        },
                        operationId = event.eventId,
                        reasonCode =
                            if (throwable is CancellationException) {
                                SyncDiagnosticReasons.CANCELLED
                            } else {
                                SyncDiagnosticReasons.APPLY_FAILURE
                            },
                        durationNanos = reporter.elapsedSince(applyStart),
                    )
                    throw throwable
                }
            val policy = PullCursorPolicyTable.forClassification(classification)
            when (policy.tally) {
                PullEventTally.Applied -> applied++
                PullEventTally.Dropped -> dropped++
                PullEventTally.NotCounted -> Unit
            }
            reporter.record(
                SyncDiagnosticStage.APPLY,
                diagnosticOutcomeOf(classification),
                operationId = event.eventId,
                reasonCode = diagnosticReasonOf(classification),
                durationNanos = reporter.elapsedSince(applyStart),
            )
            if (policy.cursor == PullCursorDecision.Hold) {
                return PageOutcome(applied, dropped, UnsafeStop(event, classification))
            }
        }
        return PageOutcome(applied, dropped, null)
    }

    /**
     * The classification of one applied event.
     *
     * An applied event also refreshes the confirmed shadow state, and so does
     * a superseded one: the state of a superseded event is already in the
     * local state, and the confirmed state of the server has to follow it. The
     * refresh can fail in exactly one way that matters here: the scope is
     * gone. A scope that is gone is a scope that cannot hold anything, so the
     * event is classified as [PullClassification.ScopeGone] and the pull stops
     * without committing.
     */
    private suspend fun classify(
        scope: SyncScope,
        lease: SyncScopeLease,
        event: SyncEvent,
        outcome: ApplyOutcome,
    ): PullClassification {
        val classification = outcome.classification()
        if (classification !is PullClassification.Applied &&
            classification !is PullClassification.Superseded
        ) {
            // A safe skip is not a confirmation: the consumer deliberately did
            // not apply the event, so there is no local state to confirm.
            return classification
        }
        return when (confirmShadow(scope, lease, event)) {
            // The confirmed state follows the server, or the shadow already
            // held a newer confirmed version and was left alone. Either way the
            // event was applied and the cursor may pass it.
            null,
            SyncShadowConfirmationOutcome.Confirmed,
            SyncShadowConfirmationOutcome.Superseded,
            -> classification

            SyncShadowConfirmationOutcome.ScopeGone -> PullClassification.ScopeGone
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
        received: Int,
        applied: Int,
        dropped: Int,
        pages: Int,
    ): PullResult {
        val unsafe = stop.classification
        // Unsafe event: the cursor holds at the last safe checkpoint. The safe
        // events earlier in this page were applied but not committed; they
        // replay idempotently on the next pull.
        if (unsafe is PullClassification.Corrupt) {
            val shelved =
                storage.shelve(
                    scope,
                    SyncDeadLetterRecord(
                        scope = scope,
                        operationId = stop.event.eventId,
                        kind = DeadLetterKind.UNREADABLE_INBOUND,
                        reasonCode = unsafe.reason,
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
                return scopeGone(reporter, received, applied, dropped, pages)
            }
        }
        val status =
            if (unsafe is PullClassification.ScopeGone) {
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
        return PullResult(status, received, applied, dropped, pages, reasonOf(unsafe))
    }

    private suspend fun commitCursor(
        checkpoint: CursorCheckpoint,
        nextCursor: SyncCursor,
        reporter: SyncDiagnosticsReporter,
    ): Boolean {
        val start = monotonicClock?.nowNanos()
        reporter.record(SyncDiagnosticStage.COMMIT, SyncDiagnosticOutcome.STARTED)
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
            reporter.record(
                SyncDiagnosticStage.COMMIT,
                SyncDiagnosticOutcome.CANCELLED,
                reasonCode = SyncDiagnosticReasons.CANCELLED,
                durationNanos = reporter.elapsedSince(start),
            )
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

    /** The diagnostics outcome of a classification. */
    private fun diagnosticOutcomeOf(classification: PullClassification): SyncDiagnosticOutcome =
        when (classification) {
            PullClassification.Applied -> SyncDiagnosticOutcome.SUCCEEDED
            PullClassification.Superseded -> SyncDiagnosticOutcome.SUPERSEDED
            is PullClassification.SafeSkip -> SyncDiagnosticOutcome.SKIPPED
            is PullClassification.TransientFailure -> SyncDiagnosticOutcome.RETRYING
            is PullClassification.Unsupported -> SyncDiagnosticOutcome.FAILED
            is PullClassification.Corrupt -> SyncDiagnosticOutcome.FAILED
            PullClassification.ScopeGone -> SyncDiagnosticOutcome.FAILED
        }

    /**
     * The reason code of the pull result. The consumer's own reason code is
     * kept for an unsafe event, because it is the only place where the
     * consumer's classification of the event survives.
     */
    private fun reasonOf(classification: PullClassification): String =
        when (classification) {
            is PullClassification.TransientFailure -> {
                classification.reason ?: SyncDiagnosticReasons.RETRYABLE_FAILURE
            }

            is PullClassification.Unsupported -> {
                classification.reason
            }

            is PullClassification.Corrupt -> {
                classification.reason
            }

            PullClassification.ScopeGone -> {
                SyncDiagnosticReasons.SCOPE_GONE
            }

            PullClassification.Applied,
            PullClassification.Superseded,
            is PullClassification.SafeSkip,
            -> {
                "safe"
            }
        }

    /**
     * The stable engine reason code of a classification. The consumer's own
     * text is never part of a diagnostics event.
     */
    private fun diagnosticReasonOf(classification: PullClassification): String =
        when (classification) {
            is PullClassification.TransientFailure -> SyncDiagnosticReasons.RETRYABLE_FAILURE
            is PullClassification.Corrupt -> SyncDiagnosticReasons.CORRUPT
            is PullClassification.Unsupported -> SyncDiagnosticReasons.UNSUPPORTED
            PullClassification.ScopeGone -> SyncDiagnosticReasons.SCOPE_GONE
            PullClassification.Applied -> SyncDiagnosticReasons.APPLIED
            is PullClassification.SafeSkip -> SyncDiagnosticReasons.SKIPPED
            PullClassification.Superseded -> SyncDiagnosticReasons.SUPERSEDED
        }
}

internal suspend fun SyncCursorStore.captureLease(scope: SyncScope): SyncScopeLease? =
    capture(scope)?.lease

internal suspend fun SyncCursorStore.isLeaseCurrent(
    scope: SyncScope,
    lease: SyncScopeLease,
): Boolean = captureLease(scope) == lease
