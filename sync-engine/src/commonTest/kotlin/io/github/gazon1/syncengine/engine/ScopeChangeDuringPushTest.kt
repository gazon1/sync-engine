package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.PushBatchResult
import io.github.gazon1.syncengine.contract.PushOutcome
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A scope or incarnation change while a push is in flight.
 *
 * The push is bound to the scope incarnation lease that was captured when the
 * cycle started. When the scope is switched or recreated while the batch is
 * still on the wire, the response of the old session must not settle the work:
 * the engine stops the cycle, and the adapter rejects the mutation.
 */
class ScopeChangeDuringPushTest {
    private val lease1 = TestLease("incarnation-1")
    private val lease2 = TestLease("incarnation-2")

    @Test
    fun aScopeChangeDuringAnInFlightPushSkipsThePullOfTheOldScope() =
        runTest {
            val storage = InMemoryStorage()
            storage.seedOutbox(outboxRecord("P1"))
            storage.seedShadow(shadowRecord(inFlightPatchId = "P1"))
            val transport = InMemoryTransport()
            val scopeProvider = InMemoryScopeProvider(testScope)
            transport.pushHandler = {
                // The account switches to another profile while the batch is in
                // flight.
                scopeProvider.current = otherScope
                PushBatchResult(listOf(PushOutcome.Accepted("P1", 1L)))
            }
            val store = InMemoryCursorStore(liveLease = lease1)
            val engine =
                SyncEngine(
                    scopeProvider = scopeProvider,
                    pushPhase =
                        PushPhase(transport, storage, store, MutableWallClock()),
                    pullPhase =
                        PullPhase(
                            transport,
                            store,
                            InMemoryApplier(),
                            storage,
                            MutableWallClock(),
                        ),
                )

            val result = engine.requestSync()

            assertTrue(result is SyncCycleResult.Ran)
            val ran = result as SyncCycleResult.Ran
            assertNotNull(ran.push)
            // The pull of the old scope is skipped: the scope changed while the
            // push was in flight.
            assertNull(ran.pull)
            assertEquals(1, transport.pushCalls.size)
            assertEquals(0, transport.pullCalls.size)
        }

    @Test
    fun anIncarnationChangeDuringAnInFlightPushCannotSettleTheOldWork() =
        runTest {
            val storage = InMemoryStorage()
            storage.seedOutbox(outboxRecord("P1"))
            storage.seedShadow(shadowRecord(inFlightPatchId = "P1"))
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1)
            transport.pushHandler = {
                // The scope is deleted and recreated: the live lease changes
                // while the batch is on the wire.
                store.liveLease = lease2
                PushBatchResult(listOf(PushOutcome.Accepted("P1", 1L)))
            }

            val summary =
                PushPhase(transport, storage, store, MutableWallClock()).run(testScope)

            // The response of the old incarnation cannot settle the work: the
            // outbox record survives and the shadow keeps its in-flight marker.
            assertEquals(1, summary.processed)
            assertEquals(0, summary.accepted)
            assertTrue(storage.settleCalls.isEmpty())
            assertTrue("P1" in storage.outbox)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals("P1", shadow.inFlightPatchId)
        }

    @Test
    fun theTransportReceivesTheLeaseOfTheIncarnationThatClaimedTheWork() =
        runTest {
            val storage = InMemoryStorage()
            storage.seedOutbox(outboxRecord("P1"))
            storage.seedShadow(shadowRecord(inFlightPatchId = "P1"))
            val transport = InMemoryTransport()
            transport.pushResult = PushBatchResult(listOf(PushOutcome.Accepted("P1", 1L)))
            val store = InMemoryCursorStore(liveLease = lease1)

            PushPhase(transport, storage, store, MutableWallClock()).run(testScope)

            // The adapter binds the request to the session of that incarnation.
            assertEquals<List<io.github.gazon1.syncengine.contract.SyncScopeLease>>(
                listOf(lease1),
                transport.pushLeases,
            )
        }
}
