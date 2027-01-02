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

            // The delayed request resumes and resolves with the scope it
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
    fun aRequestThatObservedNoScopeDoesNotRestoreTheWorkOfAnOlderRequest() =
        runTest {
            val storage = InMemoryStorage()
            storage.seedOutbox(outboxRecord("P1", scope = testScope, documentId = "doc-a"))
            storage.seedShadow(
                shadowRecord(scope = testScope, documentId = "doc-a", inFlightPatchId = "P1"),
            )

            val transport = InMemoryTransport()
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

            // The older request captures the scope and suspends before it
            // registers.
            scopeProvider.holdNextCall()
            val older = async { engine.requestSync() }
            runCurrent()
            assertTrue(
                scopeProvider.blocked,
                "the older request must be suspended inside currentScope()",
            )
            assertEquals(testScope, scopeProvider.capturedWhileBlocked)

            // The newer request observes that no scope is active anymore.
            scopeProvider.current = null
            val newer = async { engine.requestSync() }
            runCurrent()
            assertEquals(
                SyncCycleResult.NoScope,
                newer.await(),
                "the newer request must report the missing scope",
            )

            // The scope comes back before the older request resumes.
            scopeProvider.current = testScope
            scopeProvider.releaseBlockedCall()
            runCurrent()

            assertEquals(
                SyncCycleResult.Coalesced,
                older.await(),
                "the older request must not restore the work that the newer request found gone",
            )
            assertTrue(transport.pushCalls.isEmpty(), "the outdated request must not push")
            assertTrue("P1" in storage.outbox, "the outdated request must not settle the patch")

            // A request that enters the coordinator after the missing scope
            // runs the work of the active scope.
            val latest = engine.requestSync()
            assertTrue(latest is SyncCycleResult.Ran, "the newer request must run a cycle")
            assertEquals(
                listOf(listOf("P1")),
                transport.pushCalls.map { call -> call.map { it.patch.patchId } },
                "the cycle of the active scope must push the pending patch",
            )
            assertTrue("P1" !in storage.outbox)
        }

    @Test
    fun aNewerNoScopeRequestDropsAnAlreadyPendingScopedTrigger() =
        runTest {
            val coordinator = SyncCoordinator()
            val firstGate = CompletableDeferred<Unit>()
            var runs = 0

            // The first request runs a cycle and holds the runner.
            val first =
                async {
                    coordinator.requestScopedCycle(
                        resolveCurrentScope = { testScope },
                    ) {
                        runs++
                        firstGate.await()
                    }
                }
            runCurrent()
            assertEquals(1, runs, "the first cycle must be running")

            // The second request registers the trigger of another scope and
            // waits for the runner.
            val second =
                async {
                    coordinator.requestScopedCycle(
                        resolveCurrentScope = { otherScope },
                    ) {
                        runs++
                    }
                }
            runCurrent()
            assertEquals(1, runs, "the second request must wait for the runner")

            // The third request enters the coordinator later and finds no
            // active scope.
            val third =
                async {
                    coordinator.requestScopedCycle(
                        resolveCurrentScope = { null },
                    ) {
                        runs++
                    }
                }
            runCurrent()
            assertEquals(
                SyncCycleOutcome.SCOPE_GONE,
                third.await(),
                "the third request must report the missing scope",
            )
            assertEquals(1, runs, "the third request must not run a cycle")

            // The running cycle completes. The trigger that the newer request
            // invalidated must not run.
            firstGate.complete(Unit)
            runCurrent()

            assertEquals(
                SyncCycleOutcome.RAN,
                first.await(),
                "the running cycle must complete normally",
            )
            assertEquals(
                SyncCycleOutcome.COALESCED,
                second.await(),
                "the invalidated trigger must not run a cycle",
            )
            assertEquals(1, runs, "only the first cycle must run")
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
                    coordinator.requestScopedCycle(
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
                    coordinator.requestScopedCycle(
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
    fun aNoScopeRequestDoesNotDropPendingUnscopedCycle() =
        runTest {
            val coordinator = SyncCoordinator()
            val gate = CompletableDeferred<Unit>()
            var scopedRuns = 0
            var unscopedRuns = 0

            // The scoped request runs a cycle and holds the runner.
            val scoped =
                async {
                    coordinator.requestScopedCycle(
                        resolveCurrentScope = { testScope },
                    ) {
                        scopedRuns++
                        gate.await()
                    }
                }
            runCurrent()
            assertEquals(1, scopedRuns, "the scoped cycle must be running")

            // The unscoped request registers its ticket and waits for the
            // runner.
            val unscoped =
                async {
                    coordinator.requestCycle {
                        unscopedRuns++
                    }
                }
            runCurrent()
            assertEquals(
                0,
                unscopedRuns,
                "the unscoped cycle must wait for the runner",
            )

            // A newer scoped request observes that no scope is active anymore.
            // It invalidates the pending scoped work of the older requests.
            val gone =
                async {
                    coordinator.requestScopedCycle(
                        resolveCurrentScope = { null },
                    ) {
                        scopedRuns++
                    }
                }
            runCurrent()
            assertEquals(
                SyncCycleOutcome.SCOPE_GONE,
                gone.await(),
                "the newer request must report the missing scope",
            )

            // The running cycle completes and releases the runner.
            gate.complete(Unit)
            runCurrent()

            assertEquals(
                SyncCycleOutcome.RAN,
                scoped.await(),
                "the running scoped cycle must complete",
            )
            assertTrue(
                unscoped.await(),
                "the unscoped request must run its cycle: its registered trigger " +
                    "must not be lost by the invalidation of the scoped work",
            )
            assertEquals(1, unscopedRuns, "the unscoped cycle must run exactly once")
            assertEquals(
                1,
                scopedRuns,
                "the request without a scope must not run a cycle",
            )
        }

    @Test
    fun aFailingScopedCycleDoesNotDropPendingUnscopedCycle() =
        runTest {
            supervisorScope {
                val coordinator = SyncCoordinator()
                val gate = CompletableDeferred<Unit>()
                val failure = IllegalStateException("boom")
                var scopedRuns = 0
                var unscopedRuns = 0

                // The scoped request runs a cycle and holds the runner.
                val scoped =
                    async {
                        coordinator.requestScopedCycle(
                            resolveCurrentScope = { testScope },
                        ) {
                            scopedRuns++
                            gate.await()
                            throw failure
                        }
                    }
                runCurrent()
                assertEquals(1, scopedRuns, "the scoped cycle must be running")

                // The unscoped request registers its ticket and waits for the
                // runner.
                val unscoped =
                    async {
                        coordinator.requestCycle {
                            unscopedRuns++
                        }
                    }
                runCurrent()
                assertEquals(
                    0,
                    unscopedRuns,
                    "the unscoped cycle must wait for the runner",
                )

                // The scoped cycle fails. The failure must not destroy the
                // pending work of the unscoped request.
                gate.complete(Unit)
                runCurrent()

                assertFailsWith<IllegalStateException> { scoped.await() }
                assertTrue(
                    unscoped.await(),
                    "the unscoped request must run its cycle after the failure",
                )
                assertEquals(1, unscopedRuns, "the unscoped cycle must run exactly once")
                assertEquals(1, scopedRuns, "the scoped cycle must run exactly once")
            }
        }

    @Test
    fun aLateScopeResolutionDoesNotEvictThePendingWorkOfANewerRequest() =
        runTest {
            val coordinator = SyncCoordinator()
            val thirdScope = SyncScope("owner-3", "profile-3")
            val olderGate = CompletableDeferred<Unit>()
            val runningGate = CompletableDeferred<Unit>()
            var runs = 0

            // The older request enters the coordinator first and suspends
            // while it resolves the scope.
            val older =
                async {
                    coordinator.requestScopedCycle(
                        resolveCurrentScope = {
                            olderGate.await()
                            testScope
                        },
                    ) {
                        runs++
                    }
                }
            runCurrent()

            // A newer request runs a cycle and holds the runner.
            val running =
                async {
                    coordinator.requestScopedCycle(
                        resolveCurrentScope = { otherScope },
                    ) {
                        runs++
                        runningGate.await()
                    }
                }
            runCurrent()
            assertEquals(1, runs, "the newer request must run its cycle")

            // An even newer request registers its pending work behind the
            // running cycle.
            val newest =
                async {
                    coordinator.requestScopedCycle(
                        resolveCurrentScope = { thirdScope },
                    ) {
                        runs++
                    }
                }
            runCurrent()
            assertEquals(
                1,
                runs,
                "the newest request must be pending behind the running cycle",
            )

            // The older request resolves after both newer requests. It is
            // outdated: it must neither evict the pending work of the newest
            // request nor run a cycle of the outdated scope.
            olderGate.complete(Unit)
            runCurrent()

            assertEquals(
                SyncCycleOutcome.COALESCED,
                older.await(),
                "the outdated request must not run a cycle",
            )
            assertEquals(1, runs, "only the newer request runs a cycle")

            runningGate.complete(Unit)
            runCurrent()

            assertEquals(SyncCycleOutcome.RAN, running.await())
            assertEquals(
                SyncCycleOutcome.RAN,
                newest.await(),
                "the pending work of the newest request must survive the outdated request",
            )
            assertEquals(2, runs)
        }

    @Test
    fun concurrentRequestsForTheSameScopeCoalesceIntoOneFollowUpCycle() =
        runTest {
            val coordinator = SyncCoordinator()
            val cycleGate = CompletableDeferred<Unit>()
            var runs = 0

            val first =
                async {
                    coordinator.requestScopedCycle(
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
                        coordinator.requestScopedCycle(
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
                    coordinator.requestScopedCycle(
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
                coordinator.requestScopedCycle(
                    resolveCurrentScope = { testScope },
                ) {
                    runs++
                }
            assertEquals(SyncCycleOutcome.RAN, first)
            assertEquals(1, runs, "the cancelled request must not run a cycle")

            val second =
                coordinator.requestScopedCycle(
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
    fun aCancelledNewerRequestDoesNotAdvanceTheOrderOfTheProcessedRequests() =
        runTest {
            val coordinator = SyncCoordinator()
            val olderGate = CompletableDeferred<Unit>()
            val newerGate = CompletableDeferred<Unit>()
            var runs = 0

            // The older request enters the coordinator first and suspends
            // while it resolves the scope.
            val older =
                async {
                    coordinator.requestScopedCycle(
                        resolveCurrentScope = {
                            olderGate.await()
                            testScope
                        },
                    ) {
                        runs++
                    }
                }
            runCurrent()

            // The newer request is cancelled while it resolves the scope. A
            // cancelled request leaves no ticket and does not advance the order
            // of the processed requests.
            val newer =
                async {
                    coordinator.requestScopedCycle(
                        resolveCurrentScope = {
                            newerGate.await()
                            otherScope
                        },
                    ) {
                        runs++
                    }
                }
            runCurrent()
            newer.cancel()
            newer.join()

            // The older request is therefore not outdated and still runs.
            olderGate.complete(Unit)
            runCurrent()

            assertEquals(
                SyncCycleOutcome.RAN,
                older.await(),
                "the cancelled request must not make the older request outdated",
            )
            assertEquals(1, runs)
        }

    @Test
    fun aFailingScopeResolutionPropagatesAndKeepsTheCoordinatorUsable() =
        runTest {
            val coordinator = SyncCoordinator()
            val failure = IllegalStateException("scope provider failed")
            var runs = 0

            val thrown =
                assertFailsWith<IllegalStateException> {
                    coordinator.requestScopedCycle(
                        resolveCurrentScope = { throw failure },
                    ) {
                        runs++
                    }
                }
            assertTrue(thrown === failure, "the original failure must propagate")
            assertEquals(0, runs, "a failed resolution runs no cycle")

            val outcome =
                coordinator.requestScopedCycle(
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
                        coordinator.requestScopedCycle(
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
                        coordinator.requestScopedCycle(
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

    @Test
    fun aFailingCycleKeepsThePendingRequestOfAnotherScope() =
        runTest {
            supervisorScope {
                val coordinator = SyncCoordinator()
                val gate = CompletableDeferred<Unit>()
                var runs = 0

                val failing =
                    async {
                        coordinator.requestScopedCycle(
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
                        coordinator.requestScopedCycle(
                            resolveCurrentScope = { otherScope },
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
                    "the pending request of the other scope must survive the failure",
                )
                assertEquals(2, runs)
            }
        }

    @Test
    fun aFailedCycleDoesNotRestoreATriggerThatAMissingScopeInvalidated() =
        runTest {
            supervisorScope {
                val coordinator = SyncCoordinator()
                val firstGate = CompletableDeferred<Unit>()
                val secondGate = CompletableDeferred<Unit>()
                val failure = IllegalStateException("boom")
                var runs = 0

                // The first request runs a cycle and holds the runner.
                val first =
                    async {
                        coordinator.requestScopedCycle(
                            resolveCurrentScope = { testScope },
                        ) {
                            runs++
                            if (runs == 1) {
                                firstGate.await()
                            } else {
                                // The follow-up cycle of the same scope fails.
                                secondGate.await()
                                throw failure
                            }
                        }
                    }
                runCurrent()
                assertEquals(1, runs, "the first cycle must be running")

                // Two requests of the same scope register and wait for the
                // runner.
                val second =
                    async {
                        coordinator.requestScopedCycle(
                            resolveCurrentScope = { testScope },
                        ) {
                            runs++
                        }
                    }
                val third =
                    async {
                        coordinator.requestScopedCycle(
                            resolveCurrentScope = { testScope },
                        ) {
                            runs++
                        }
                    }
                runCurrent()
                assertEquals(1, runs, "the pending requests must wait for the runner")

                // The running cycle completes. Its runner claims the two
                // pending requests and runs the follow-up cycle of the same
                // scope.
                firstGate.complete(Unit)
                runCurrent()
                assertEquals(
                    2,
                    runs,
                    "the follow-up cycle of the same scope must run",
                )

                // A newer request observes that no scope is active anymore. It
                // invalidates the pending work of the older requests.
                val newer =
                    async {
                        coordinator.requestScopedCycle(
                            resolveCurrentScope = { null },
                        ) {
                            runs++
                        }
                    }
                runCurrent()
                assertEquals(
                    SyncCycleOutcome.SCOPE_GONE,
                    newer.await(),
                    "the newer request must report the missing scope",
                )

                // The running cycle fails. The tickets it claimed must not be
                // restored: they are the work the newer request invalidated.
                secondGate.complete(Unit)
                runCurrent()

                val thrown = assertFailsWith<IllegalStateException> { first.await() }
                assertEquals(
                    failure.message,
                    thrown.message,
                    "the original failure must propagate",
                )
                assertEquals(
                    SyncCycleOutcome.COALESCED,
                    second.await(),
                    "the invalidated trigger must not run a cycle",
                )
                assertEquals(
                    SyncCycleOutcome.COALESCED,
                    third.await(),
                    "the invalidated trigger must not run a cycle",
                )
                assertEquals(
                    2,
                    runs,
                    "no cycle of the invalidated scope must run after the failure",
                )

                // The coordinator stays usable: a request with an active
                // scope registers and runs its cycle.
                val afterwards =
                    coordinator.requestScopedCycle(
                        resolveCurrentScope = { testScope },
                    ) {
                        runs++
                    }
                assertEquals(SyncCycleOutcome.RAN, afterwards)
                assertEquals(3, runs, "the coordinator stays usable after the failure")
            }
        }

    @Test
    fun theCancellationOfAWaitingCallerKeepsTheTicketOfAnotherCaller() =
        runTest {
            val coordinator = SyncCoordinator()
            val gate = CompletableDeferred<Unit>()
            var runs = 0

            val running =
                async {
                    coordinator.requestScopedCycle(
                        resolveCurrentScope = { testScope },
                    ) {
                        runs++
                        gate.await()
                    }
                }
            runCurrent()
            assertEquals(1, runs)

            val cancelled =
                async {
                    coordinator.requestScopedCycle(
                        resolveCurrentScope = { testScope },
                    ) {
                        runs++
                    }
                }
            val waiting =
                async {
                    coordinator.requestScopedCycle(
                        resolveCurrentScope = { testScope },
                    ) {
                        runs++
                    }
                }
            runCurrent()

            cancelled.cancel()
            cancelled.join()

            gate.complete(Unit)
            runCurrent()

            assertEquals(SyncCycleOutcome.RAN, running.await())
            assertEquals(
                2,
                runs,
                "the ticket of the waiting caller must survive the cancellation of another caller",
            )
            assertEquals(
                SyncCycleOutcome.COALESCED,
                waiting.await(),
                "the waiting caller joined the cycle of the running caller",
            )
        }

    @Test
    fun aCancelledWaitingCallerLeavesNoTriggerForTheRunnerHandoff() =
        runTest {
            val coordinator = SyncCoordinator()
            val gate = CompletableDeferred<Unit>()
            var runs = 0

            val active =
                async {
                    coordinator.requestScopedCycle(
                        resolveCurrentScope = { testScope },
                    ) {
                        runs++
                        gate.await()
                    }
                }
            runCurrent()
            assertEquals(1, runs)

            // The caller waits for the runner and is cancelled while it waits.
            val cancelled =
                async {
                    coordinator.requestScopedCycle(
                        resolveCurrentScope = { testScope },
                    ) {
                        runs++
                    }
                }
            runCurrent()
            cancelled.cancel()
            cancelled.join()

            // The running cycle completes and hands the runner over. The
            // trigger of the cancelled caller must not survive the handoff.
            gate.complete(Unit)
            runCurrent()

            assertEquals(SyncCycleOutcome.RAN, active.await())
            assertEquals(
                1,
                runs,
                "the cancelled caller must leave no trigger behind",
            )

            // The coordinator stays usable after the cancellation.
            val next =
                async {
                    coordinator.requestScopedCycle(
                        resolveCurrentScope = { testScope },
                    ) {
                        runs++
                    }
                }
            runCurrent()
            assertEquals(SyncCycleOutcome.RAN, next.await())
            assertEquals(2, runs)
        }
}
