package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.PullPage
import io.github.gazon1.syncengine.contract.SyncCursor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The units of the pull pipeline that are not the apply stage: the fetch, the
 * validation of a page and the arithmetic that decides where to ask next.
 *
 * Each of them is a small piece of behavior that can be asked about on its
 * own, without running a pull cycle around it.
 */
class PullPaginationUnitsTest {
    private val lease = TestLease("incarnation-1")

    @Test
    fun aValidPageMakesEveryEventReadable() {
        val events = listOf(testEvent("e1"), testEvent("e2"))
        val validation =
            PullPageValidator.validate(
                PullPage(events, SyncCursor("c1"), hasMore = true),
                SyncCursor("c0"),
            )

        assertNull(validation.violation)
        assertEquals(events, validation.readable)
        assertTrue(!validation.exhausted)
    }

    @Test
    fun aViolatingPageMakesNoEventReadable() {
        // A page whose position cannot be trusted cannot say which of its
        // events the next request would deliver again, so it applies nothing.
        val validation =
            PullPageValidator.validate(
                PullPage(listOf(testEvent("e1")), null, hasMore = true),
                SyncCursor("c0"),
            )

        assertEquals("invalid-page:events-without-next-cursor", validation.violation)
        assertTrue(validation.readable.isEmpty())
    }

    @Test
    fun everyProtocolViolationOfAPageIsBoundedByTheValidator() {
        val cases =
            listOf(
                Triple(
                    PullPage(emptyList(), null, hasMore = true),
                    SyncCursor("c0"),
                    "invalid-page:has-more-without-next-cursor",
                ),
                Triple(
                    PullPage(emptyList(), SyncCursor("c0"), hasMore = true),
                    SyncCursor("c0"),
                    "invalid-page:no-cursor-progress",
                ),
                Triple(
                    PullPage(listOf(testEvent("e1")), null, hasMore = false),
                    SyncCursor("c0"),
                    "invalid-page:events-without-next-cursor",
                ),
                Triple(
                    PullPage(listOf(testEvent("e1")), SyncCursor("c0"), hasMore = false),
                    SyncCursor("c0"),
                    "invalid-page:no-cursor-progress",
                ),
                Triple(
                    PullPage(listOf(testEvent("e1")), null, hasMore = true),
                    SyncCursor("c0"),
                    "invalid-page:events-without-next-cursor",
                ),
            )
        for ((page, requested, expected) in cases) {
            val validation = PullPageValidator.validate(page, requested)
            assertEquals(expected, validation.violation, page.toString())
            assertTrue(validation.readable.isEmpty(), page.toString())
        }
    }

    @Test
    fun anEmptyTerminalPageIsTheEndOfTheFeed() {
        val validation =
            PullPageValidator.validate(
                PullPage(emptyList(), null, hasMore = false),
                SyncCursor("c0"),
            )

        assertNull(validation.violation)
        assertTrue(validation.exhausted)
    }

    @Test
    fun thePaginationPolicyOnlyCountsADifferentCursorAsProgress() {
        assertTrue(!PullPagination.hasProgress(null, SyncCursor("c0")))
        assertTrue(!PullPagination.hasProgress(SyncCursor("c0"), SyncCursor("c0")))
        assertTrue(PullPagination.hasProgress(SyncCursor("c1"), SyncCursor("c0")))
        assertTrue(PullPagination.hasProgress(SyncCursor("c1"), null))
    }

    @Test
    fun theFetcherAsksTheTransportForTheRequestedPositionAndThePageLimit() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(PullPage(listOf(testEvent("e1")), SyncCursor("c1"), false))
            val fetcher = PullPageFetcher(transport, pageLimit = 25)

            val result = fetcher.fetch(SyncCursor("c0"), lease)

            assertEquals(1, transport.pullCalls.size)
            assertEquals(SyncCursor("c0"), transport.pullCalls.single().first)
            assertEquals(25, transport.pullCalls.single().second)
            val page = (result as PullFetchResult.Page).page
            assertEquals(listOf("e1"), page.events.map { it.eventId })
        }

    @Test
    fun theFetcherTurnsAFailedFetchIntoAFailedFetchAndNotIntoAProtocolViolation() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullException = IllegalStateException("network down")
            val fetcher = PullPageFetcher(transport, pageLimit = 100)

            val result = fetcher.fetch(null, lease)

            assertTrue(result is PullFetchResult.Failed)
        }

    @Test
    fun theFetcherPropagatesACancellation() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullException = CancellationException("cancelled fetch")
            val fetcher = PullPageFetcher(transport, pageLimit = 100)

            assertFailsWith<CancellationException> {
                fetcher.fetch(null, lease)
            }
        }
}
