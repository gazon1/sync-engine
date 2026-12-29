package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.ApplyOutcome
import io.github.gazon1.syncengine.contract.PushBatchResult
import io.github.gazon1.syncengine.contract.PushOutcome
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncScopeProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A scope provider that can hold one call of [currentScope] after it has captured
 * the current scope but before it returns it.
 *
 * The barrier makes the out-of-order capture of issue #37 deterministic: the
 * delayed call returns the scope it captured before the scope switched, but it
 * returns it after the request of the new scope was registered.
 */
internal class BlockingScopeProvider(
    var current: SyncScope? = testScope,
) : SyncScopeProvider {
    private val release = CompletableDeferred<Unit>()
    private var armed = false

    /** True while a call is suspended inside [currentScope]. */
    var blocked: Boolean = false
        private set

    /** The scope the blocked call captured before it was suspended. */
    var capturedWhileBlocked: SyncScope? = null
        private set

    /** Holds the next call of [currentScope] until [releaseBlockedCall] is called. */
    fun holdNextCall() {
        armed = true
    }

    /** Lets the held call return the scope it captured. */
    fun releaseBlockedCall() {
        release.complete(Unit)
    }

    override suspend fun currentScope(): SyncScope? {
        val captured = current
        if (armed) {
            armed = false
            blocked = true
            capturedWhileBlocked = captured
            release.await()
        }
        return captured
    }
}

class ScopeCaptureOrderTest {
    @Test
    fun outOfOrderScopeCaptureDoesNotDropTheTriggerOfTheActiveScope() =
        runTest {
            val storage = InMemoryStorage()
            storage.seedOutbox(outboxRecord("P1", scope = testScope, documentId = "doc-a"))
            storage.seedShadow(
                shadowRecord(scope = testScope, documentId = "doc-a", inFlightPatchId = "P1"),
            )
            storage.seedOutbox(outboxRecord("P2", scope = otherScope, documentId = "doc-b"))
            storage.seedShadow(
                shadowRecord(scope = otherScope, documentId = "doc-b", inFlightPatchId = "P2"),
            )

            val gate = CompletableDeferred<Unit>()
            val transport = InMemoryTransport()
            transport.pushGate = gate
            transport.pushHandler = { patches ->
                PushBatchResult(patches.map { PushOutcome.Accepted(it.patch.patchId, 1L) })
            }
            val store = InMemoryCursorStore(liveLease = TestLease("inc-1"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            val scopeProvider = BlockingScopeProvider(testScope)
            val engine =
                SyncEngine(
                    scopeProvider = scopeProvider,
                    pushPhase = PushPhase(transport, storage, store, MutableWallClock()),
                    pullPhase = PullPhase(transport, store, applier, storage, MutableWallClock()),
                )

            // A cycle of the old scope is running and blocks in the push phase.
            val active = async { engine.requestSync() }
            runCurrent()
            assertEquals(
                listOf(listOf("P1")),
                transport.pushCalls.map { call -> call.map { it.patch.patchId } },
            )

            // A second request captures the old scope and suspends inside the
            // scope provider before it can register.
            scopeProvider.holdNextCall()
            val delayed = async { engine.requestSync() }
            runCurrent()
            assertTrue(scopeProvider.blocked, "the request must be suspended inside currentScope()")
            assertEquals(testScope, scopeProvider.capturedWhileBlocked)

            // The active scope switches while the request is suspended.
            scopeProvider.current = otherScope

            // The request of the now active scope registers and stays pending
            // behind the running cycle.
            val current = async { engine.requestSync() }
            runCurrent()
            assertEquals(
                1,
                transport.pushCalls.size,
                "the request of the active scope must be pending behind the running cycle",
            )

            // The delayed request resumes and registers with the scope it
            // captured before the switch.
            scopeProvider.releaseBlockedCall()
            runCurrent()

            gate.complete(Unit)
            runCurrent()

            val activeResult = active.await()
            val delayedResult = delayed.await()
            val currentResult = current.await()

            assertTrue(activeResult is SyncCycleResult.Ran)
            assertEquals(
                SyncCycleResult.Coalesced,
                delayedResult,
                "the delayed request of the old scope must not run a cycle",
            )
            assertTrue(
                currentResult is SyncCycleResult.Ran,
                "the trigger of the active scope must not be lost",
            )
            assertEquals(
                listOf(listOf("P1"), listOf("P2")),
                transport.pushCalls.map { call -> call.map { it.patch.patchId } },
                "the cycle of the active scope must run after the running cycle",
            )
            assertTrue("P1" !in storage.outbox)
            assertTrue("P2" !in storage.outbox)
        }

    @Test
    fun aRequestWhoseScopeDisappearsBeforeTheRegistrationIsDropped() =
        runTest {
            val storage = InMemoryStorage()
            storage.seedOutbox(outboxRecord("P1", scope = testScope, documentId = "doc-a"))
            storage.seedShadow(
                shadowRecord(scope = testScope, documentId = "doc-a", inFlightPatchId = "P1"),
            )

            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = TestLease("inc-1"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            val scopeProvider = BlockingScopeProvider(testScope)
            val engine =
                SyncEngine(
                    scopeProvider = scopeProvider,
                    pushPhase = PushPhase(transport, storage, store, MutableWallClock()),
                    pullPhase = PullPhase(transport, store, applier, storage, MutableWallClock()),
                )

            // The request captures the scope and suspends before it registers.
            scopeProvider.holdNextCall()
            val request = async { engine.requestSync() }
            runCurrent()
            assertTrue(scopeProvider.blocked)

            // The scope is gone while the request is suspended.
            scopeProvider.current = null
            scopeProvider.releaseBlockedCall()
            runCurrent()

            assertEquals(SyncCycleResult.NoScope, request.await())
            assertTrue(transport.pushCalls.isEmpty(), "a gone scope must not push")
            assertEquals(0, store.captureCount, "a gone scope must not capture a checkpoint")
        }
}
