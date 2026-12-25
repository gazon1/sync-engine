package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.ApplyOutcome
import io.github.gazon1.syncengine.contract.PullPage
import io.github.gazon1.syncengine.contract.SyncCursor
import io.github.gazon1.syncengine.contract.SyncEventKind
import io.github.gazon1.syncengine.contract.SyncValue
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The confirmed shadow state follows the server.
 *
 * A document that was pulled and applied leaves the confirmed state of the
 * shadow at the state the server holds, so that the next outbound diff is
 * taken against the server and not against a stale snapshot. The confirmation
 * is a separate durable operation of the storage, guarded by the captured
 * lease, and it never touches the in-flight state of the shadow.
 */
class PullShadowConfirmationTest {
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
    fun anAppliedInboundDocumentConfirmsTheConfirmedStateOfTheServer() =
        runTest {
            val transport = InMemoryTransport()
            val payload =
                SyncValue.ObjectValue(
                    mapOf(
                        "title" to SyncValue.Text("remote"),
                        "done" to SyncValue.BooleanValue(false),
                    ),
                )
            transport.pullPages.add(pageWith(testEvent("e1", version = 7L, payload = payload)))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val storage = InMemoryStorage()
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)

            val result = phase(transport, store, applier, storage).run(testScope)

            assertEquals(PullStatus.COMMITTED, result.status)
            val call = storage.confirmCalls.single()
            assertEquals(testScope, call.scope)
            assertEquals("Task", call.confirmation.documentType)
            assertEquals("doc-1", call.confirmation.documentId)
            assertEquals(7L, call.confirmation.confirmedVersion)
            assertEquals(payload.fields, call.confirmation.confirmedFields)
            assertEquals(lease, call.lease)
        }

    @Test
    fun aDocumentThisDeviceNeverPushedGetsItsShadowOnTheFirstPull() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(pageWith(testEvent("e1")))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val storage = InMemoryStorage()
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)

            phase(transport, store, applier, storage).run(testScope)

            // The shadow did not exist before the pull: the confirmation
            // inserts it, because the next diff is taken against it.
            val shadow =
                storage.shadows[
                    storage.shadowKey(testScope, "Task", "doc-1"),
                ]
            assertEquals(2L, shadow?.confirmedVersion)
            assertEquals(
                mapOf("title" to SyncValue.Text("remote")),
                shadow?.confirmedFields,
            )
        }

    @Test
    fun aDeletedEventConfirmsNothingAndCreatesNoShadow() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(
                pageWith(
                    testEvent(
                        "e1",
                        kind = SyncEventKind.DELETED,
                        payload = SyncValue.ObjectValue(mapOf("title" to SyncValue.Text("gone"))),
                    ),
                ),
            )
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val storage = InMemoryStorage()
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)

            val result = phase(transport, store, applier, storage).run(testScope)

            assertEquals(PullStatus.COMMITTED, result.status)
            assertTrue(storage.confirmCalls.isEmpty())
            assertTrue(storage.shadows.isEmpty())
        }

    @Test
    fun anEventWithoutADocumentConfirmsNothing() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(pageWith(testEvent("e1", payload = null)))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val storage = InMemoryStorage()
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)

            phase(transport, store, applier, storage).run(testScope)

            assertTrue(storage.confirmCalls.isEmpty())
            assertTrue(storage.shadows.isEmpty())
        }

    @Test
    fun anEventThatWasNotAppliedConfirmsNothing() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(pageWith(testEvent("e1")))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val storage = InMemoryStorage()
            val applier = InMemoryApplier(outcome = ApplyOutcome.Skipped)

            phase(transport, store, applier, storage).run(testScope)

            // Nothing was applied, so there is nothing to confirm.
            assertTrue(storage.confirmCalls.isEmpty())
        }

    @Test
    fun aStaleLeaseEndsThePullWithoutWritingTheConfirmation() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(pageWith(testEvent("e1")))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val storage = InMemoryStorage()
            // The scope was deleted while the pull was running: the storage
            // refuses the confirmation.
            storage.liveLease = TestLease("incarnation-2")
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)

            val result = phase(transport, store, applier, storage).run(testScope)

            assertEquals(PullStatus.SCOPE_GONE, result.status)
            assertEquals(1, storage.staleConfirmRejections)
            assertTrue(storage.shadows.isEmpty())
            assertEquals(0, store.commitCount)
            assertEquals(SyncCursor("c0"), store.committed)
        }

    @Test
    fun anOldPullDoesNotOverwriteANewerConfirmedVersion() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(pageWith(testEvent("e1", version = 3L)))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val storage = InMemoryStorage()
            storage.seedShadow(shadowRecord(confirmedVersion = 9L))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)

            val result = phase(transport, store, applier, storage).run(testScope)

            // The event was applied, so the cursor may pass it; but the shadow
            // keeps the newer confirmed state.
            assertEquals(PullStatus.COMMITTED, result.status)
            assertEquals(SyncCursor("c1"), store.committed)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]
            assertEquals(9L, shadow?.confirmedVersion)
            assertEquals(
                mapOf("title" to SyncValue.Text("confirmed")),
                shadow?.confirmedFields,
            )
        }

    @Test
    fun theInFlightMarkerAndTheInFlightFieldsSurviveTheConfirmation() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(pageWith(testEvent("e1", version = 5L)))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val storage = InMemoryStorage()
            storage.seedShadow(
                shadowRecord(
                    confirmedVersion = 1L,
                    inFlightPatchId = "patch-9",
                    inFlightFields = mapOf("title" to SyncValue.Text("pending")),
                ),
            )
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)

            phase(transport, store, applier, storage).run(testScope)

            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]
            assertEquals(5L, shadow?.confirmedVersion)
            assertEquals("patch-9", shadow?.inFlightPatchId)
            assertEquals(
                mapOf("title" to SyncValue.Text("pending")),
                shadow?.inFlightFields,
            )
        }

    @Test
    fun theProductionCompositionCannotOmitTheConfirmation() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(pageWith(testEvent("e1")))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val storage = InMemoryStorage()
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            val engine =
                SyncEngine(
                    scopeProvider = InMemoryScopeProvider(testScope),
                    pushPhase =
                        PushPhase(transport, storage, store, MutableWallClock()),
                    pullPhase =
                        PullPhase(transport, store, applier, storage, MutableWallClock()),
                )

            engine.requestSync()

            // The engine is composed with the phases and the storage; there is
            // no way to compose it without the storage, and the storage is the
            // only place the confirmed state is written.
            assertEquals(1, storage.confirmCalls.size)
            assertEquals(
                "Task",
                storage.confirmCalls
                    .single()
                    .confirmation.documentType,
            )
        }
}
