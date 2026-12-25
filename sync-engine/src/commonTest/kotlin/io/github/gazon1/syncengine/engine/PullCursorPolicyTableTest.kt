package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.PullPage
import io.github.gazon1.syncengine.contract.SyncCursor
import io.github.gazon1.syncengine.contract.SyncEvent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The page/cursor policy matrix of the contract specification, executed as one
 * table.
 *
 * Every row states the shape of the fetched page and the observable result of
 * the pull: the status, the stable reason code, the number of applied events,
 * the number of cursor commits and the number of fetches. The table is the
 * executable form of the normative matrix, so a change of one row is a change
 * of the policy and not of a single scenario.
 */
class PullCursorPolicyTableTest {
    private val lease = TestLease("incarnation-1")

    private data class PageCase(
        val name: String,
        val events: List<SyncEvent>,
        val nextCursor: String?,
        val hasMore: Boolean,
        val expectedStatus: PullStatus,
        val expectedReason: String?,
        val expectedApplied: Int,
        val expectedCommits: Int,
        val expectedFetches: Int,
    )

    private val cases =
        listOf(
            PageCase(
                name = "empty terminal page advances nothing and completes",
                events = emptyList(),
                nextCursor = null,
                hasMore = false,
                expectedStatus = PullStatus.COMMITTED,
                expectedReason = null,
                expectedApplied = 0,
                expectedCommits = 0,
                expectedFetches = 1,
            ),
            PageCase(
                name = "empty terminal page with a repeated cursor advances nothing",
                events = emptyList(),
                nextCursor = "c0",
                hasMore = false,
                expectedStatus = PullStatus.COMMITTED,
                expectedReason = null,
                expectedApplied = 0,
                expectedCommits = 0,
                expectedFetches = 1,
            ),
            PageCase(
                name = "empty terminal page with an advancing cursor commits it",
                events = emptyList(),
                nextCursor = "c1",
                hasMore = false,
                expectedStatus = PullStatus.COMMITTED,
                expectedReason = null,
                expectedApplied = 0,
                expectedCommits = 1,
                expectedFetches = 1,
            ),
            PageCase(
                name = "empty page with more to come and an advancing cursor fetches on",
                events = emptyList(),
                nextCursor = "c1",
                hasMore = true,
                expectedStatus = PullStatus.COMMITTED,
                expectedReason = null,
                expectedApplied = 0,
                expectedCommits = 1,
                expectedFetches = 2,
            ),
            PageCase(
                name = "empty page with more to come and no cursor is a protocol error",
                events = emptyList(),
                nextCursor = null,
                hasMore = true,
                expectedStatus = PullStatus.HELD,
                expectedReason = "invalid-page:has-more-without-next-cursor",
                expectedApplied = 0,
                expectedCommits = 0,
                expectedFetches = 1,
            ),
            PageCase(
                name = "empty page with more to come and a repeated cursor makes no progress",
                events = emptyList(),
                nextCursor = "c0",
                hasMore = true,
                expectedStatus = PullStatus.HELD,
                expectedReason = "invalid-page:no-cursor-progress",
                expectedApplied = 0,
                expectedCommits = 0,
                expectedFetches = 1,
            ),
            PageCase(
                name = "page with events and an advancing cursor commits it",
                events = listOf(testEvent("e1")),
                nextCursor = "c1",
                hasMore = false,
                expectedStatus = PullStatus.COMMITTED,
                expectedReason = null,
                expectedApplied = 1,
                expectedCommits = 1,
                expectedFetches = 1,
            ),
            PageCase(
                name = "page with events and no cursor is a protocol error",
                events = listOf(testEvent("e1")),
                nextCursor = null,
                hasMore = false,
                expectedStatus = PullStatus.HELD,
                expectedReason = "invalid-page:events-without-next-cursor",
                expectedApplied = 0,
                expectedCommits = 0,
                expectedFetches = 1,
            ),
            PageCase(
                name = "page with events and a repeated cursor makes no progress",
                events = listOf(testEvent("e1")),
                nextCursor = "c0",
                hasMore = false,
                expectedStatus = PullStatus.HELD,
                expectedReason = "invalid-page:no-cursor-progress",
                expectedApplied = 0,
                expectedCommits = 0,
                expectedFetches = 1,
            ),
            PageCase(
                name = "page with events and more to come fetches the next page",
                events = listOf(testEvent("e1")),
                nextCursor = "c1",
                hasMore = true,
                expectedStatus = PullStatus.COMMITTED,
                expectedReason = null,
                expectedApplied = 1,
                expectedCommits = 1,
                expectedFetches = 2,
            ),
            PageCase(
                name = "page with events, more to come and no cursor is a protocol error",
                events = listOf(testEvent("e1")),
                nextCursor = null,
                hasMore = true,
                expectedStatus = PullStatus.HELD,
                expectedReason = "invalid-page:has-more-without-next-cursor",
                expectedApplied = 0,
                expectedCommits = 0,
                expectedFetches = 1,
            ),
        )

    @Test
    fun everyPageShapeFollowsTheCursorPolicy() =
        runTest {
            for (case in cases) {
                val transport = InMemoryTransport()
                transport.pullPages.add(
                    PullPage(case.events, case.nextCursor?.let { SyncCursor(it) }, case.hasMore),
                )
                val store =
                    InMemoryCursorStore(
                        liveLease = lease,
                        initialCursor = SyncCursor("c0"),
                    )
                val applier = InMemoryApplier()
                val phase =
                    PullPhase(transport, store, applier, InMemoryStorage(), MutableWallClock())

                val result = phase.run(testScope)

                assertEquals(case.expectedStatus, result.status, case.name)
                assertEquals(case.expectedReason, result.reasonCode, case.name)
                assertEquals(case.expectedApplied, result.applied, case.name)
                assertEquals(case.expectedCommits, store.commitCount, case.name)
                assertEquals(case.expectedFetches, transport.pullCalls.size, case.name)
                // An invalid page is rejected before any event is applied.
                assertEquals(case.expectedApplied, applier.calls.size, case.name)
            }
        }

    @Test
    fun aHeldPageNeverCommitsAndNeverRefetchesTheSamePage() =
        runTest {
            for (case in cases.filter { it.expectedStatus == PullStatus.HELD }) {
                val transport = InMemoryTransport()
                transport.pullPages.add(
                    PullPage(case.events, case.nextCursor?.let { SyncCursor(it) }, case.hasMore),
                )
                val store =
                    InMemoryCursorStore(
                        liveLease = lease,
                        initialCursor = SyncCursor("c0"),
                    )
                val applier = InMemoryApplier()
                val phase =
                    PullPhase(transport, store, applier, InMemoryStorage(), MutableWallClock())

                phase.run(testScope)

                // The cursor stays at the last safe checkpoint and the page is not
                // requested again: the next request would repeat the same page.
                assertEquals(SyncCursor("c0"), store.committed, case.name)
                assertEquals(1, transport.pullCalls.size, case.name)
                assertEquals(SyncCursor("c0"), transport.pullCalls.single().first, case.name)
            }
        }
}
