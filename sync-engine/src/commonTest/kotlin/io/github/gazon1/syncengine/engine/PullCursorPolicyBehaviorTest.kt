package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.ApplyOutcome
import io.github.gazon1.syncengine.contract.DeadLetterKind
import io.github.gazon1.syncengine.contract.PullPage
import io.github.gazon1.syncengine.contract.SyncCursor
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What the cursor-policy table means for a pull cycle: which outcomes let the
 * cursor advance, which ones hold it, and how each of them is counted in the
 * summary of the pull.
 */
class PullCursorPolicyBehaviorTest {
    private val lease = TestLease("incarnation-1")

    private fun phase(
        transport: InMemoryTransport,
        store: InMemoryCursorStore,
        applier: InMemoryApplier,
        storage: InMemoryStorage = InMemoryStorage(),
    ) = PullPhase(transport, store, applier, storage, MutableWallClock())

    private fun pageWith(event: io.github.gazon1.syncengine.contract.SyncEvent) =
        PullPage(listOf(event), SyncCursor("c1"), false)

    @Test
    fun anAppliedEventIsCountedAsAppliedAndLetsTheCursorAdvance() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(pageWith(testEvent("e1")))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.COMMITTED, result.status)
            assertEquals(1, result.received)
            assertEquals(1, result.applied)
            assertEquals(0, result.dropped)
            assertEquals(SyncCursor("c1"), store.committed)
        }

    @Test
    fun aSupersededEventIsCountedAsAppliedAndLetsTheCursorAdvance() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(pageWith(testEvent("e1")))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Superseded)

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.COMMITTED, result.status)
            assertEquals(1, result.applied)
            assertEquals(0, result.dropped)
            assertEquals(SyncCursor("c1"), store.committed)
        }

    @Test
    fun aSkippedEventIsCountedAsDroppedAndLetsTheCursorAdvance() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(pageWith(testEvent("e1")))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Skipped)

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.COMMITTED, result.status)
            assertEquals(0, result.applied)
            assertEquals(1, result.dropped)
            assertEquals(SyncCursor("c1"), store.committed)
        }

    @Test
    fun aRetryableEventIsCountedAsDroppedAndHoldsTheCursor() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(pageWith(testEvent("e1")))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.RetryableFailure("storage-busy"))

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.HELD, result.status)
            assertEquals(0, result.applied)
            assertEquals(1, result.dropped)
            assertEquals(SyncCursor("c0"), store.committed)
        }

    @Test
    fun anUnsupportedEventIsCountedAsNeitherAndHoldsTheCursor() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(pageWith(testEvent("e1")))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val applier =
                InMemoryApplier(outcome = ApplyOutcome.Unsupported("unknown-protocol-version"))

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.HELD, result.status)
            assertEquals(0, result.applied)
            assertEquals(0, result.dropped)
            assertEquals(SyncCursor("c0"), store.committed)
        }

    @Test
    fun aCorruptEventIsCountedAsNeitherHoldsTheCursorAndIsShelved() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(pageWith(testEvent("e1")))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val storage = InMemoryStorage()
            val applier = InMemoryApplier(outcome = ApplyOutcome.Corrupt("unreadable-payload"))

            val result = phase(transport, store, applier, storage).run(testScope)

            assertEquals(PullStatus.HELD, result.status)
            assertEquals(0, result.applied)
            assertEquals(0, result.dropped)
            assertEquals(SyncCursor("c0"), store.committed)
            assertEquals(1, storage.deadLetters.size)
            assertEquals(DeadLetterKind.UNREADABLE_INBOUND, storage.deadLetters.single().kind)
        }

    @Test
    fun aScopeGoneEventIsCountedAsNeitherAndEndsTheCycle() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(pageWith(testEvent("e1")))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.ScopeGone)

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.SCOPE_GONE, result.status)
            assertEquals(0, result.applied)
            assertEquals(0, result.dropped)
            assertEquals(SyncCursor("c0"), store.committed)
        }

    @Test
    fun theFirstUnsafeEventBoundsTheApplicablePrefixOfThePage() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(
                PullPage(
                    listOf(testEvent("e1"), testEvent("e2"), testEvent("e3")),
                    SyncCursor("c1"),
                    false,
                ),
            )
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val applier =
                InMemoryApplier().apply {
                    behavior = { _, _, event ->
                        if (event.eventId == "e2") {
                            ApplyOutcome.Corrupt("unreadable-payload")
                        } else {
                            ApplyOutcome.Applied
                        }
                    }
                }

            val result = phase(transport, store, applier).run(testScope)

            // The event behind the hole is never applied: the page stops at the
            // first event that could not be dealt with.
            assertEquals(listOf("e1", "e2"), applier.calls.map { it.event.eventId })
            assertEquals(PullStatus.HELD, result.status)
            assertEquals(1, result.applied)
            assertEquals(0, result.dropped)
            assertTrue(store.commitCount == 0)
            assertEquals(SyncCursor("c0"), store.committed)
        }
}
