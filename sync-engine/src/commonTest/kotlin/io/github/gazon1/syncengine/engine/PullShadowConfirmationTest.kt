package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.ApplyOutcome
import io.github.gazon1.syncengine.contract.PullPage
import io.github.gazon1.syncengine.contract.SyncCursor
import io.github.gazon1.syncengine.contract.SyncEventKind
import io.github.gazon1.syncengine.contract.SyncValue
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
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
    fun aSupersededEventConfirmsTheConfirmedStateOfTheServer() =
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
            // The event is already represented in the local state: this is
            // what the server sends again after a crash between the apply and
            // the confirmation.
            val applier = InMemoryApplier(outcome = ApplyOutcome.Superseded)

            val result = phase(transport, store, applier, storage).run(testScope)

            // The change is in the local state, so the cursor may pass the
            // event, and the confirmed state of the server is confirmed too.
            assertEquals(PullStatus.COMMITTED, result.status)
            assertEquals(SyncCursor("c1"), store.committed)
            assertEquals(1, result.applied)
            val call = storage.confirmCalls.single()
            assertEquals(testScope, call.scope)
            assertEquals("Task", call.confirmation.documentType)
            assertEquals("doc-1", call.confirmation.documentId)
            assertEquals(7L, call.confirmation.confirmedVersion)
            assertEquals(payload.fields, call.confirmation.confirmedFields)
            assertEquals(lease, call.lease)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]
            assertEquals(7L, shadow?.confirmedVersion)
            assertEquals(payload.fields, shadow?.confirmedFields)
        }

    @Test
    fun aCrashBetweenApplyAndConfirmationIsRecoveredByTheRedelivery() =
        runTest {
            val transport = InMemoryTransport()
            val event = testEvent("e1", version = 4L)
            transport.pullPages.add(pageWith(event))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val storage = InMemoryStorage()
            var confirmAttempts = 0
            storage.beforeConfirm = {
                confirmAttempts++
                if (confirmAttempts == 1) {
                    throw IllegalStateException("persistence failed")
                }
            }
            val applier = InMemoryApplier()
            // The first delivery applies the event; the redelivery finds the
            // state already there and reports the event as superseded.
            applier.behavior = { _, _, _ ->
                if (applier.calls.size == 1) ApplyOutcome.Applied else ApplyOutcome.Superseded
            }

            val failure =
                runCatching {
                    phase(transport, store, applier, storage).run(testScope)
                }.exceptionOrNull()

            // The event was applied, but the confirmation crashed: neither the
            // shadow nor the cursor moved.
            assertIs<IllegalStateException>(failure)
            assertEquals(1, applier.calls.size)
            assertEquals(1, confirmAttempts)
            assertTrue(storage.confirmCalls.isEmpty())
            assertTrue(storage.shadows.isEmpty())
            assertEquals(0, store.commitCount)
            assertEquals(SyncCursor("c0"), store.committed)

            // The next pull gets the same event again, and this time the
            // confirmation succeeds.
            transport.pullPages.add(pageWith(event))
            val second = phase(transport, store, applier, storage).run(testScope)

            assertEquals(PullStatus.COMMITTED, second.status)
            assertEquals(2, applier.calls.size)
            // The confirmation was really repeated, not merely skipped.
            assertEquals(2, confirmAttempts)
            assertEquals(1, storage.confirmCalls.size)
            assertEquals(SyncCursor("c1"), store.committed)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]
            assertEquals(4L, shadow?.confirmedVersion)
            assertEquals(
                mapOf("title" to SyncValue.Text("remote")),
                shadow?.confirmedFields,
            )
        }

    @Test
    fun aSupersededOldEventDoesNotOverwriteANewerConfirmedVersion() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(pageWith(testEvent("e1", version = 3L)))
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val storage = InMemoryStorage()
            storage.seedShadow(shadowRecord(confirmedVersion = 9L))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Superseded)

            val result = phase(transport, store, applier, storage).run(testScope)

            // The event is already represented locally, so the cursor may
            // pass it; but the shadow keeps the newer confirmed state.
            assertEquals(PullStatus.COMMITTED, result.status)
            assertEquals(SyncCursor("c1"), store.committed)
            assertEquals(1, storage.confirmCalls.size)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]
            assertEquals(9L, shadow?.confirmedVersion)
            assertEquals(
                mapOf("title" to SyncValue.Text("confirmed")),
                shadow?.confirmedFields,
            )
        }

    @Test
    fun anUnsafeOutcomeConfirmsNothing() =
        runTest {
            val unsafe =
                listOf(
                    ApplyOutcome.RetryableFailure("busy"),
                    ApplyOutcome.Corrupt("unreadable-payload"),
                    ApplyOutcome.Unsupported("newer-protocol"),
                    ApplyOutcome.ScopeGone,
                )
            for (outcome in unsafe) {
                val transport = InMemoryTransport()
                transport.pullPages.add(pageWith(testEvent("e1")))
                val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
                val storage = InMemoryStorage()
                val applier = InMemoryApplier(outcome = outcome)

                phase(transport, store, applier, storage).run(testScope)

                // The event was not safely dealt with, so there is nothing to
                // confirm and the cursor does not move.
                assertTrue(storage.confirmCalls.isEmpty(), "confirmed on $outcome")
                assertTrue(storage.shadows.isEmpty(), "shadow written on $outcome")
                assertEquals(0, store.commitCount, "cursor committed on $outcome")
                assertEquals(SyncCursor("c0"), store.committed)
            }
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
