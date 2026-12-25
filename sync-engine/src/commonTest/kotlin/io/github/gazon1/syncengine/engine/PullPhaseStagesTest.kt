package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.ApplyOutcome
import io.github.gazon1.syncengine.contract.PullPage
import io.github.gazon1.syncengine.contract.SyncCursor
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The durable boundaries of a pull cycle.
 *
 * A pull is not one transaction: it is a sequence of boundaries, and a crash
 * between two of them has to leave the local state consistent. The boundaries
 * are
 *
 * - after the fetch and before the validation of the page,
 * - after the validation and before the apply of the first event,
 * - after the apply and before the cursor commit,
 * - during and after the cursor commit.
 *
 * Every case below states what the engine had already done when the boundary
 * was reached and what a restart finds.
 */
class PullPhaseStagesTest {
    private val lease = TestLease("incarnation-1")

    private fun phase(
        transport: InMemoryTransport,
        store: InMemoryCursorStore,
        applier: InMemoryApplier,
        storage: InMemoryStorage = InMemoryStorage(),
        maxPages: Int = 100,
    ) = PullPhase(transport, store, applier, storage, MutableWallClock(), maxPages = maxPages)

    @Test
    fun theStagesRunInTheOrderFetchValidateApplyCommit() =
        runTest {
            val order = mutableListOf<String>()
            val transport = InMemoryTransport()
            transport.pullPages.add(
                PullPage(listOf(testEvent("e1"), testEvent("e2")), SyncCursor("c1"), false),
            )
            transport.onPull = { _, _ -> order += "fetch" }
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            store.onCommit = { order += "commit" }
            val applier = InMemoryApplier()
            applier.onApply = { event -> order += "apply:" + event.eventId }

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.COMMITTED, result.status)
            assertEquals(listOf("fetch", "apply:e1", "apply:e2", "commit"), order)
        }

    @Test
    fun anInvalidPageIsRejectedAfterTheFetchAndBeforeAnyApply() =
        runTest {
            val order = mutableListOf<String>()
            val transport = InMemoryTransport()
            // More to come without a next cursor: the page cannot be validated.
            transport.pullPages.add(PullPage(listOf(testEvent("e1")), null, true))
            transport.onPull = { _, _ -> order += "fetch" }
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            store.onCommit = { order += "commit" }
            val applier = InMemoryApplier()
            applier.onApply = { event -> order += "apply:" + event.eventId }

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.HELD, result.status)
            assertEquals("invalid-page:has-more-without-next-cursor", result.reasonCode)
            assertEquals(listOf("fetch"), order)
            assertEquals(SyncCursor("c0"), store.committed)
        }

    @Test
    fun anUnsafeEventStopsThePageBeforeTheCursorCommit() =
        runTest {
            val order = mutableListOf<String>()
            val transport = InMemoryTransport()
            transport.pullPages.add(
                PullPage(listOf(testEvent("e1"), testEvent("e2")), SyncCursor("c1"), false),
            )
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            store.onCommit = { order += "commit" }
            val applier = InMemoryApplier()
            applier.behavior = { _, _, event ->
                if (event.eventId == "e2") {
                    ApplyOutcome.Corrupt("unreadable-payload")
                } else {
                    ApplyOutcome.Applied
                }
            }
            applier.onApply = { event -> order += "apply:" + event.eventId }

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.HELD, result.status)
            assertEquals(listOf("apply:e1", "apply:e2"), order)
            assertEquals(0, store.commitCount)
            assertEquals(SyncCursor("c0"), store.committed)
        }

    @Test
    fun aCommitFailureLeavesTheAppliedEventsUncommittedAndReplayable() =
        runTest {
            val order = mutableListOf<String>()
            val transport = InMemoryTransport()
            transport.pullPages.add(PullPage(listOf(testEvent("e1")), SyncCursor("c1"), false))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            store.commitThrows = IllegalStateException("commit failed")
            val applier = InMemoryApplier(idempotent = true)
            applier.onApply = { event -> order += "apply:" + event.eventId }

            val result = phase(transport, store, applier).run(testScope)

            // The event was applied, but the cursor did not advance: the next
            // cycle replays the same event, and the applier has to be idempotent.
            assertEquals(PullStatus.HELD, result.status)
            assertEquals("commit-failure", result.reasonCode)
            assertEquals(listOf("apply:e1"), order)
            assertEquals(1, result.applied)
            assertEquals(SyncCursor("c0"), store.committed)
        }

    @Test
    fun aRestartAfterACommitFailureReplaysTheEventsAndThenCommits() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(PullPage(listOf(testEvent("e1")), SyncCursor("c1"), false))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            store.commitThrows = IllegalStateException("commit failed")
            val applier = InMemoryApplier(idempotent = true)
            val first = phase(transport, store, applier).run(testScope)
            assertEquals(PullStatus.HELD, first.status)

            store.commitThrows = null
            transport.pullPages.add(PullPage(listOf(testEvent("e1")), SyncCursor("c1"), false))
            val second = phase(transport, store, applier).run(testScope)

            // The replayed event is applied again (idempotently) and the cursor
            // advances only after the safe outcome of the replay.
            assertEquals(PullStatus.COMMITTED, second.status)
            assertEquals(2, applier.calls.size)
            assertEquals(SyncCursor("c1"), store.committed)
        }
}
