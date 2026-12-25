package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.ApplyOutcome
import io.github.gazon1.syncengine.contract.DeadLetterKind
import io.github.gazon1.syncengine.contract.PullPage
import io.github.gazon1.syncengine.contract.SyncCursor
import io.github.gazon1.syncengine.contract.SyncValue
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The cursor policy of an inbound event the applier could not apply safely.
 *
 * A corrupt, an unsupported and a retryable event hold the cursor at the last
 * safe checkpoint; a skipped and a superseded event are safe and let the cursor
 * advance. A corrupt event is additionally shelved as an unreadable inbound
 * dead letter, so the payload is not lost.
 */
class PullCursorHoldsAtUnreadableEventTest {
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
    fun aCorruptEventHoldsTheCursorAndShelvesTheUnreadablePayload() =
        runTest {
            val transport = InMemoryTransport()
            val payload = SyncValue.ObjectValue(mapOf("title" to SyncValue.Text("remote")))
            transport.pullPages.add(pageWith(testEvent("e1", payload = payload)))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val storage = InMemoryStorage()
            val applier =
                InMemoryApplier().apply {
                    outcome = ApplyOutcome.Corrupt("unreadable-payload")
                }

            val result = phase(transport, store, applier, storage).run(testScope)

            assertEquals(PullStatus.HELD, result.status)
            assertEquals(SyncCursor("c0"), store.committed)
            assertEquals(0, store.commitCount)
            assertEquals(1, storage.deadLetters.size)
            val deadLetter = storage.deadLetters.single()
            assertEquals(DeadLetterKind.UNREADABLE_INBOUND, deadLetter.kind)
            assertEquals("e1", deadLetter.operationId)
            assertEquals("Task", deadLetter.documentType)
            assertEquals("doc-1", deadLetter.documentId)
            assertEquals(2L, deadLetter.documentVersion)
            assertEquals(payload, deadLetter.payload)
        }

    @Test
    fun anUnsupportedEventHoldsTheCursorWithoutADeadLetter() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(pageWith(testEvent("e1")))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val storage = InMemoryStorage()
            val applier =
                InMemoryApplier().apply {
                    outcome = ApplyOutcome.Unsupported("unknown-protocol-version")
                }

            val result = phase(transport, store, applier, storage).run(testScope)

            assertEquals(PullStatus.HELD, result.status)
            assertEquals("unknown-protocol-version", result.reasonCode)
            assertEquals(SyncCursor("c0"), store.committed)
            assertTrue(storage.deadLetters.isEmpty())
        }

    @Test
    fun aRetryableEventHoldsTheCursorWithoutADeadLetter() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(pageWith(testEvent("e1")))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val storage = InMemoryStorage()
            val applier =
                InMemoryApplier().apply {
                    outcome = ApplyOutcome.RetryableFailure("storage-busy")
                }

            val result = phase(transport, store, applier, storage).run(testScope)

            assertEquals(PullStatus.HELD, result.status)
            assertEquals("storage-busy", result.reasonCode)
            assertEquals(SyncCursor("c0"), store.committed)
            assertTrue(storage.deadLetters.isEmpty())
        }

    @Test
    fun aSkippedEventIsSafeAndLetsTheCursorAdvance() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(pageWith(testEvent("e1")))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val applier =
                InMemoryApplier().apply {
                    outcome = ApplyOutcome.Skipped
                }

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.COMMITTED, result.status)
            assertEquals(SyncCursor("c1"), store.committed)
        }

    @Test
    fun aSupersededEventIsSafeAndLetsTheCursorAdvance() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(pageWith(testEvent("e1")))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val applier =
                InMemoryApplier().apply {
                    outcome = ApplyOutcome.Superseded
                }

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.COMMITTED, result.status)
            assertEquals(SyncCursor("c1"), store.committed)
        }

    @Test
    fun theEventsBeforeAnUnreadableEventAreAppliedButNotCommitted() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(
                PullPage(
                    listOf(testEvent("e1"), testEvent("e2")),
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

            assertEquals(PullStatus.HELD, result.status)
            assertEquals(1, result.applied)
            assertEquals(0, store.commitCount)
            assertEquals(SyncCursor("c0"), store.committed)
        }
}
