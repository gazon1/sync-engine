package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.ApplyOutcome
import io.github.gazon1.syncengine.contract.CursorCheckpoint
import io.github.gazon1.syncengine.contract.DeadLetterKind
import io.github.gazon1.syncengine.contract.PullPage
import io.github.gazon1.syncengine.contract.SyncCursor
import io.github.gazon1.syncengine.contract.SyncCursorStore
import io.github.gazon1.syncengine.contract.SyncDeadLetterRecord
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
    val status: PullStatus,
    val received: Int,
    val applied: Int,
    val pages: Int,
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
 */
public class PullPhase(
    private val transport: SyncTransport,
    private val cursorStore: SyncCursorStore,
    private val applier: SyncEventApplier,
    private val storage: SyncStorage,
    private val wallClock: WallClock,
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
     */
    public suspend fun run(scope: SyncScope): PullResult {
        val checkpoint =
            captureCheckpoint(scope)
                ?: return PullResult(PullStatus.SCOPE_GONE, 0, 0, 0, "no-live-lease")
        return run(scope, checkpoint)
    }

    internal suspend fun captureCheckpoint(scope: SyncScope): CursorCheckpoint? =
        cursorStore.capture(scope)

    internal suspend fun run(
        scope: SyncScope,
        checkpoint: CursorCheckpoint,
    ): PullResult {
        val lease: SyncScopeLease = checkpoint.lease
        var cursor: SyncCursor? = checkpoint.cursor
        var received = 0
        var applied = 0
        var pages = 0
        var hasCommittedPage = false

        while (pages < maxPages) {
            if (!cursorStore.isLeaseCurrent(scope, lease)) {
                return PullResult(PullStatus.SCOPE_GONE, received, applied, pages, "scope-gone")
            }
            pages++

            val page: PullPage =
                try {
                    transport.pull(cursor, pageLimit, lease)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (e: Exception) {
                    if (!cursorStore.isLeaseCurrent(scope, lease)) {
                        return PullResult(
                            PullStatus.SCOPE_GONE,
                            received,
                            applied,
                            pages,
                            "scope-gone",
                        )
                    }
                    // Fetch failure after a committed page leaves a partial cycle
                    // with durable progress; before any commit it is a full failure.
                    return PullResult(
                        if (hasCommittedPage) PullStatus.HELD else PullStatus.FAILED,
                        received,
                        applied,
                        pages,
                        "pull-failure",
                    )
                }

            if (!cursorStore.isLeaseCurrent(scope, lease)) {
                return PullResult(PullStatus.SCOPE_GONE, received, applied, pages, "scope-gone")
            }

            received += page.events.size

            if (page.hasMore) {
                if (page.nextCursor == null) {
                    return PullResult(
                        PullStatus.HELD,
                        received,
                        applied,
                        pages,
                        "invalid-page:has-more-without-next-cursor",
                    )
                }
                if (page.nextCursor == cursor) {
                    return PullResult(
                        PullStatus.HELD,
                        received,
                        applied,
                        pages,
                        "invalid-page:no-cursor-progress",
                    )
                }
            }

            if (page.events.isNotEmpty()) {
                if (page.nextCursor == null) {
                    return PullResult(
                        PullStatus.HELD,
                        received,
                        applied,
                        pages,
                        "invalid-page:events-without-next-cursor",
                    )
                }
                if (page.nextCursor == cursor) {
                    return PullResult(
                        PullStatus.HELD,
                        received,
                        applied,
                        pages,
                        "invalid-page:no-cursor-progress",
                    )
                }
            }

            val stop = applyPage(scope, lease, page.events) { applied++ }
            if (stop != null) {
                val unsafe = stop.outcome
                // Unsafe event: cursor holds at the last committed checkpoint. The
                // safe events earlier in this page were applied but not committed;
                // they replay idempotently on the next pull.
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
                    if (!shelved) {
                        return PullResult(
                            PullStatus.SCOPE_GONE,
                            received,
                            applied,
                            pages,
                            "scope-gone",
                        )
                    }
                }
                val status =
                    if (unsafe is ApplyOutcome.ScopeGone) {
                        PullStatus.SCOPE_GONE
                    } else {
                        PullStatus.HELD
                    }
                return PullResult(status, received, applied, pages, reasonOf(unsafe))
            }

            val nextCursor = page.nextCursor
            if (nextCursor != null && nextCursor != cursor) {
                try {
                    // Conditional commit against the same captured lease. Reusing the
                    // original checkpoint means a scope deletion/recreation mid-cycle
                    // makes the lease stale and the commit is rejected by the store.
                    cursorStore.commit(checkpoint, nextCursor)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (e: Exception) {
                    // Commit did not land. Events are applied; the cursor is not
                    // advanced, so a later cycle replays idempotently. Only the
                    // store's lease check decides whether the scope is gone.
                    val stale = !cursorStore.isLeaseCurrent(scope, lease)
                    return PullResult(
                        if (stale) PullStatus.SCOPE_GONE else PullStatus.HELD,
                        received,
                        applied,
                        pages,
                        "commit-failure",
                    )
                }
                hasCommittedPage = true
                cursor = nextCursor
            }

            if (!page.hasMore) break
            if (pages == maxPages) {
                return PullResult(
                    PullStatus.HELD,
                    received,
                    applied,
                    pages,
                    "page-limit-reached",
                )
            }
        }

        return PullResult(PullStatus.COMMITTED, received, applied, pages)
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
        onSafe: () -> Unit,
    ): UnsafeStop? {
        for (event in events) {
            val outcome = applier.apply(scope, lease, event)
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

    private fun reasonOf(outcome: ApplyOutcome): String =
        when (outcome) {
            is ApplyOutcome.RetryableFailure -> outcome.reasonCode

            is ApplyOutcome.Corrupt -> outcome.reasonCode

            is ApplyOutcome.Unsupported -> outcome.reasonCode

            ApplyOutcome.ScopeGone -> "scope-gone"

            ApplyOutcome.Applied,
            ApplyOutcome.Skipped,
            ApplyOutcome.Superseded,
            -> "safe"
        }
}

internal suspend fun SyncCursorStore.captureLease(scope: SyncScope): SyncScopeLease? =
    capture(scope)?.lease

internal suspend fun SyncCursorStore.isLeaseCurrent(
    scope: SyncScope,
    lease: SyncScopeLease,
): Boolean = captureLease(scope) == lease
