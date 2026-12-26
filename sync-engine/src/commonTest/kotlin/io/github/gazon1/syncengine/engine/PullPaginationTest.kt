package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.PullPage
import io.github.gazon1.syncengine.contract.SyncCursor
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The pagination behavior of a pull cycle: how many pages a cycle may fetch,
 * where the cursor of the cycle ends and what a cycle that runs out of pages
 * reports.
 */
class PullPaginationTest {
    private val lease = TestLease("incarnation-1")

    private fun page(
        next: String,
        hasMore: Boolean = true,
        events: List<io.github.gazon1.syncengine.contract.SyncEvent> = emptyList(),
    ) = PullPage(events, SyncCursor(next), hasMore)

    @Test
    fun everyPageIsFetchedFromTheCursorThePreviousPageCommitted() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(page("c1"))
            transport.pullPages.add(page("c2"))
            transport.pullPages.add(page("c3", hasMore = false))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val phase =
                PullPhase(
                    transport,
                    store,
                    InMemoryApplier(),
                    InMemoryStorage(),
                    MutableWallClock(),
                )

            val result = phase.run(testScope)

            assertEquals(PullStatus.COMMITTED, result.status)
            assertEquals(3, result.pages)
            assertEquals(
                listOf(SyncCursor("c0"), SyncCursor("c1"), SyncCursor("c2")),
                transport.pullCalls.map { it.first },
            )
            assertEquals(SyncCursor("c3"), store.committed)
            assertEquals(3, store.commitCount)
        }

    @Test
    fun aCycleThatReachesThePageLimitIsNeverReportedAsCommitted() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(page("c1"))
            transport.pullPages.add(page("c2"))
            transport.pullPages.add(page("c3"))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val phase =
                PullPhase(
                    transport,
                    store,
                    InMemoryApplier(),
                    InMemoryStorage(),
                    MutableWallClock(),
                    maxPages = 2,
                )

            val result = phase.run(testScope)

            // The safe prefix stays committed, but the cycle is not complete: the
            // next request would return another page.
            assertEquals(PullStatus.HELD, result.status)
            assertEquals("page-limit-reached", result.reasonCode)
            assertEquals(2, result.pages)
            assertEquals(2, transport.pullCalls.size)
            assertEquals(SyncCursor("c2"), store.committed)
            assertEquals(2, store.commitCount)
        }

    @Test
    fun thePageLimitIsPerCycleAndTheNextCycleResumesFromTheCommittedCursor() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(page("c1"))
            transport.pullPages.add(page("c2"))
            transport.pullPages.add(page("c3", hasMore = false))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val phase =
                PullPhase(
                    transport,
                    store,
                    InMemoryApplier(),
                    InMemoryStorage(),
                    MutableWallClock(),
                    maxPages = 2,
                )

            val first = phase.run(testScope)
            assertEquals(PullStatus.HELD, first.status)
            assertEquals(SyncCursor("c2"), store.committed)

            val second = phase.run(testScope)

            // The second cycle continues after the committed cursor, not after the
            // cursor the first cycle never reached.
            assertEquals(PullStatus.COMMITTED, second.status)
            assertEquals(SyncCursor("c3"), store.committed)
            assertEquals(SyncCursor("c2"), transport.pullCalls[2].first)
        }

    @Test
    fun aTerminalPageWithoutMoreEndsTheCycleEvenWhenTheCursorDoesNotAdvance() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(PullPage(emptyList(), null, hasMore = false))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val phase =
                PullPhase(
                    transport,
                    store,
                    InMemoryApplier(),
                    InMemoryStorage(),
                    MutableWallClock(),
                )

            val result = phase.run(testScope)

            assertEquals(PullStatus.COMMITTED, result.status)
            assertEquals(1, result.pages)
            assertEquals(0, store.commitCount)
            assertNotNull(store.committed)
            assertEquals(SyncCursor("c0"), store.committed)
        }
}
