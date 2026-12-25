package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.PushBatchResult
import io.github.gazon1.syncengine.contract.PushOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The boundaries of a push cycle: which work a cycle may send, and which work
 * belongs to the next cycle.
 *
 * The claim of the outbox is the boundary. A record that is enqueued while a
 * batch is in flight is not part of that batch, and two concurrent cycles never
 * send the same record twice, because the claim of a record excludes it from the
 * claim of every other cycle.
 */
class PushCycleBoundaryTest {
    private fun phase(
        storage: InMemoryStorage,
        transport: InMemoryTransport,
    ) = PushPhase(
        transport,
        storage,
        InMemoryCursorStore(liveLease = TestLease("inc-1")),
        MutableWallClock(),
    )

    private fun seedPending(
        storage: InMemoryStorage,
        patchId: String,
        documentId: String,
    ) {
        storage.seedOutbox(outboxRecord(patchId, documentId = documentId))
        storage.seedShadow(
            shadowRecord(documentId = documentId, inFlightPatchId = patchId),
        )
    }

    @Test
    fun aRecordEnqueuedDuringAnInFlightPushIsDeliveredByTheNextCycle() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", "doc-1")

            transport.pushHandler = { patches ->
                // The record is enqueued while the batch is already in flight.
                seedPending(storage, "P2", "doc-2")
                PushBatchResult(
                    patches.map { PushOutcome.Accepted(it.patch.patchId, 2L) },
                )
            }

            val phase = phase(storage, transport)

            phase.run(testScope)

            // The cycle sends exactly the records it claimed.
            assertEquals(
                listOf(listOf("P1")),
                transport.pushCalls.map { call -> call.map { it.patch.patchId } },
            )
            // The record of the next cycle is pending and unsent.
            assertTrue("P2" in storage.outbox)

            phase.run(testScope)

            assertEquals(
                listOf(listOf("P1"), listOf("P2")),
                transport.pushCalls.map { call -> call.map { it.patch.patchId } },
            )
            assertFalse("P2" in storage.outbox)
        }

    @Test
    fun twoConcurrentPushesNeverSendTheSameRecordTwice() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", "doc-1")

            val gate = CompletableDeferred<Unit>()
            transport.pushGate = gate
            transport.pushHandler = { patches ->
                PushBatchResult(
                    patches.map { PushOutcome.Accepted(it.patch.patchId, 2L) },
                )
            }

            val first = async { phase(storage, transport).run(testScope) }
            // The first cycle has claimed the record and waits in the transport.
            runCurrent()
            val second = async { phase(storage, transport).run(testScope) }
            // The second cycle claims nothing: the record is already claimed.
            runCurrent()

            gate.complete(Unit)

            val firstSummary = first.await()
            val secondSummary = second.await()

            assertEquals(1, transport.pushCalls.size)
            assertEquals(
                listOf("P1"),
                transport.pushCalls.single().map { it.patch.patchId },
            )
            assertEquals(1, firstSummary.processed)
            assertEquals(0, secondSummary.processed)
        }
}
