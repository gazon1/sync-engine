package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.PullPage
import io.github.gazon1.syncengine.contract.SyncCursor
import io.github.gazon1.syncengine.contract.SyncEvent
import io.github.gazon1.syncengine.contract.SyncScopeLease
import io.github.gazon1.syncengine.contract.SyncTransport
import kotlinx.coroutines.CancellationException

/** The result of one fetch of a page. */
internal sealed interface PullFetchResult {
    /** The page the server answered with. */
    data class Page(
        val page: PullPage,
    ) : PullFetchResult

    /**
     * The fetch failed. A failed fetch is not a protocol violation and not a
     * held cursor: it is a fetch that did not happen.
     */
    data object Failed : PullFetchResult
}

/**
 * The fetch stage of the pull: one page of the feed, asked for by position.
 *
 * The rules that govern *where to ask next* are the rules of the pagination
 * policy ([PullPagination]) and the rules that govern *what to do with what
 * came back* are the rules of the page validator ([PullPageValidator]). The
 * fetch itself is the third thing, and it is a separate unit so that it can be
 * tested on its own: a test can hand the fetcher a transport that answers with
 * pages and ask it what it asked for, without running a pull.
 */
internal class PullPageFetcher(
    private val transport: SyncTransport,
    private val pageLimit: Int,
) {
    /**
     * Asks the server for the events after [cursor]. A null [cursor] is the
     * adapter's initial position and never an error.
     *
     * An ordinary failure of the transport becomes [PullFetchResult.Failed]; a
     * cancellation propagates to the caller.
     */
    suspend fun fetch(
        cursor: SyncCursor?,
        lease: SyncScopeLease,
    ): PullFetchResult =
        try {
            PullFetchResult.Page(transport.pull(cursor, pageLimit, lease))
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            PullFetchResult.Failed
        }
}

/**
 * What the validate stage made of a page.
 *
 * @property readable the events that may be applied, in the order the server sent them.
 * @property violation the protocol violation that blocks the page, if any.
 * @property exhausted whether the page carries nothing at all - no events and
 *   no more pages - and the feed is therefore done.
 */
internal data class PullPageValidation(
    val readable: List<SyncEvent>,
    val violation: String?,
    val exhausted: Boolean,
)

/**
 * The validate stage: reads a page and says what may be applied.
 *
 * A page may carry a violation - a page whose cursor does not advance while it
 * claims more to come, or a page with events and no next cursor. The
 * violation bounds what may be applied: a violating page applies nothing at
 * all, because a page whose position cannot be trusted cannot say which of its
 * events the next request would deliver again.
 */
internal object PullPageValidator {
    /**
     * The validation of [page], which was requested with [requested].
     *
     * [requested] is the cursor the page was asked for; a page that answers
     * with the same cursor did not advance.
     */
    fun validate(
        page: PullPage,
        requested: SyncCursor?,
    ): PullPageValidation {
        val violation = violationOf(page, requested)
        return PullPageValidation(
            readable = if (violation == null) page.events else emptyList(),
            violation = violation,
            exhausted = page.events.isEmpty() && !page.hasMore,
        )
    }

    private fun violationOf(
        page: PullPage,
        requested: SyncCursor?,
    ): String? {
        // The events of a page are checked before the flag of the page: a page
        // that carries events and no cursor is wrong in the same way whether
        // it claims more pages or not, and the reason of the matrix is the one
        // of the events.
        if (page.events.isNotEmpty()) {
            if (page.nextCursor == null) {
                return SyncDiagnosticReasons.PAGE_INVALID_EVENTS_WITHOUT_CURSOR
            }
            if (page.nextCursor == requested) {
                return SyncDiagnosticReasons.PAGE_INVALID_NO_PROGRESS
            }
        }
        if (page.hasMore) {
            if (page.nextCursor == null) {
                return SyncDiagnosticReasons.PAGE_INVALID_MORE_WITHOUT_CURSOR
            }
            if (page.nextCursor == requested) {
                return SyncDiagnosticReasons.PAGE_INVALID_NO_PROGRESS
            }
        }
        return null
    }
}

/**
 * The pagination policy: where to ask next, and when to stop asking.
 *
 * The cursor of the pull is opaque: the engine never parses it and never mints
 * one. The policy therefore cannot compare positions the way the source
 * application compares log positions; it compares the cursor of the page with
 * the cursor the page was requested with, and progress is exactly the absence
 * of that equality. A page that does not advance the cursor must not be asked
 * for again, and the pull ends rather than asks.
 */
internal object PullPagination {
    /**
     * Whether [next] moves the pull past the position it read from.
     *
     * A null [next] advances nothing, and a [next] that equals [requested] is
     * the same page again.
     */
    fun hasProgress(
        next: SyncCursor?,
        requested: SyncCursor?,
    ): Boolean = next != null && next != requested
}
