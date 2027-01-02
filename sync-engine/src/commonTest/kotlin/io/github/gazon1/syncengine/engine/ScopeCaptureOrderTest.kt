package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.ApplyOutcome
import io.github.gazon1.syncengine.contract.PushBatchResult
import io.github.gazon1.syncengine.contract.PushOutcome
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncScopeProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

    @Test
    fun aSuspendedScopeResolutionDoesNotBlockTheCompletionOfTheRunningCycle() =
        runTest {
            val coordinator = SyncCoordinator()
            val cycleGate = CompletableDeferred<Unit>()
            val resolverGate = CompletableDeferred<Unit>()
            var runs = 0

            val running =
                async {
                    coordinator.requestCycle(
                        scope = testScope,
                        resolveCurrentScope = { testScope },
                    ) {
                        runs++
                        cycleGate.await()
                    }
                }
            runCurrent()
            assertEquals(1, runs, "the first cycle must be running")

            // The second request suspends while it resolves the scope. The
            // resolution is an operation of the consumer: it must not hold an
            // internal lock of the coordinator while it runs.
            val suspended =
                async {
                    coordinator.requestCycle(
                        scope = testScope,
                        resolveCurrentScope = {
                            resolverGate.await()
                            testScope
                        },
                    ) {
                        runs++
                    }
                }
            runCurrent()

            // The running cycle completes although the other request still
            // resolves the scope.
            cycleGate.complete(Unit)
            runCurrent()
            assertTrue(
                running.isCompleted,
                "the running cycle must not wait for a suspended scope resolution",
            )
            assertEquals(1, runs, "the suspended request must not have run a cycle yet")

            resolverGate.complete(Unit)
            runCurrent()
            assertEquals(
                SyncCycleOutcome.RAN,
                suspended.await(),
                "the released request must run its cycle",
            )
            assertEquals(2, runs)
        }

    @Test
    fun aLateScopeResolutionDoesNotEvictThePendingWorkOfANewerRequest() =
        runTest {
            val coordinator = SyncCoordinator()
            val olderGate = CompletableDeferred<Unit>()
            var runs = 0

            // The older request enters the coordinator first and suspends
            // while it resolves the scope.
            val older =
                async {
                    coordinator.requestCycle(
                        scope = testScope,
                        resolveCurrentScope = {
                            olderGate.await()
                            testScope
                        },
                    ) {
                        runs++
                    }
                }
            runCurrent()

            // The newer request resolves the current scope and registers. It
            // must not wait for the suspended resolution of the older one.
            val newer =
                async {
                    coordinator.requestCycle(
                        scope = otherScope,
                        resolveCurrentScope = { otherScope },
                    ) {
                        runs++
                    }
                }
            runCurrent()
            assertEquals(1, runs, "the newer request must run its cycle")

            // The older request resolves with the scope it captured before the
            // switch. It is outdated: it must neither evict the pending work
            // of the newer request nor run a cycle of the outdated scope.
            olderGate.complete(Unit)
            runCurrent()

            assertEquals(
                SyncCycleOutcome.COALESCED,
                older.await(),
                "the outdated request must not run a cycle",
            )
            assertEquals(1, runs, "only the newer request runs a cycle")
        }

    @Test
    fun concurrentRequestsForTheSameScopeCoalesceIntoOneFollowUpCycle() =
        runTest {
            val coordinator = SyncCoordinator()
            val cycleGate = CompletableDeferred<Unit>()
            var runs = 0

            val first =
                async {
                    coordinator.requestCycle(
                        scope = testScope,
                        resolveCurrentScope = { testScope },
                    ) {
                        runs++
                        cycleGate.await()
                    }
                }
            runCurrent()
            assertEquals(1, runs)

            val others =
                List(5) {
                    async {
                        coordinator.requestCycle(
                            scope = testScope,
                            resolveCurrentScope = { testScope },
                        ) {
                            runs++
                        }
                    }
                }
            runCurrent()

            cycleGate.complete(Unit)
            runCurrent()
            val outcomes = others.awaitAll()

            assertEquals(
                2,
                runs,
                "the pending triggers of the same scope coalesce into one follow-up cycle",
            )
            assertEquals(5, outcomes.count { it == SyncCycleOutcome.COALESCED })
            assertEquals(0, outcomes.count { it == SyncCycleOutcome.RAN })
        }

    @Test
    fun aCancelledScopeResolutionLeavesNoTicketAndKeepsTheCoordinatorUsable() =
        runTest {
            val coordinator = SyncCoordinator()
            val resolverGate = CompletableDeferred<Unit>()
            var runs = 0

            val cancelled =
                async {
                    coordinator.requestCycle(
                        scope = testScope,
                        resolveCurrentScope = {
                            resolverGate.await()
                            testScope
                        },
                    ) {
                        runs++
                    }
                }
            runCurrent()

            cancelled.cancel()
            cancelled.join()

            // The coordinator is still usable and the cancelled request left
            // no pending ticket behind.
            val first =
                coordinator.requestCycle(
                    scope = testScope,
                    resolveCurrentScope = { testScope },
                ) {
                    runs++
                }
            assertEquals(SyncCycleOutcome.RAN, first)
            assertEquals(1, runs, "the cancelled request must not run a cycle")

            val second =
                coordinator.requestCycle(
                    scope = testScope,
                    resolveCurrentScope = { testScope },
                ) {
                    runs++
                }
            assertEquals(SyncCycleOutcome.RAN, second)
            assertEquals(
                2,
                runs,
                "the cancelled request must not leave a pending ticket",
            )
        }

    @Test
    fun aFailingScopeResolutionPropagatesAndKeepsTheCoordinatorUsable() =
        runTest {
            val coordinator = SyncCoordinator()
            val failure = IllegalStateException("scope provider failed")
            var runs = 0

            val thrown =
                assertFailsWith<IllegalStateException> {
                    coordinator.requestCycle(
                        scope = testScope,
                        resolveCurrentScope = { throw failure },
                    ) {
                        runs++
                    }
                }
            assertTrue(thrown === failure, "the original failure must propagate")
            assertEquals(0, runs, "a failed resolution runs no cycle")

            val outcome =
                coordinator.requestCycle(
                    scope = testScope,
                    resolveCurrentScope = { testScope },
                ) {
                    runs++
                }
            assertEquals(SyncCycleOutcome.RAN, outcome)
            assertEquals(1, runs, "the coordinator stays usable after a failed resolution")
        }

    @Test
    fun aFailingCycleKeepsThePendingScopedRequest() =
        runTest {
            supervisorScope {
                val coordinator = SyncCoordinator()
                val gate = CompletableDeferred<Unit>()
                var runs = 0

                val failing =
                    async {
                        coordinator.requestCycle(
                            scope = testScope,
                            resolveCurrentScope = { testScope },
                        ) {
                            runs++
                            gate.await()
                            throw IllegalStateException("boom")
                        }
                    }
                runCurrent()

                val pending =
                    async {
                        coordinator.requestCycle(
                            scope = testScope,
                            resolveCurrentScope = { testScope },
                        ) {
                            runs++
                        }
                    }
                runCurrent()

                gate.complete(Unit)
                assertFailsWith<IllegalStateException> { failing.await() }
                assertEquals(
                    SyncCycleOutcome.RAN,
                    pending.await(),
                    "the pending request must run after the failure of the cycle",
                )
                assertEquals(2, runs)
            }
        }
}
