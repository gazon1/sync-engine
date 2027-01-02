package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.ApplyOutcome
import io.github.gazon1.syncengine.contract.PullPage
import io.github.gazon1.syncengine.contract.PushBatchResult
import io.github.gazon1.syncengine.contract.PushOutcome
import io.github.gazon1.syncengine.contract.SyncCursor
import io.github.gazon1.syncengine.contract.SyncDiagnosticEvent
import io.github.gazon1.syncengine.contract.SyncDiagnosticOutcome
import io.github.gazon1.syncengine.contract.SyncDiagnosticStage
import io.github.gazon1.syncengine.contract.SyncDiagnostics
import io.github.gazon1.syncengine.contract.SyncScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncCoordinatorTest {
    @Test
    fun concurrentTriggersCoalesceAndCyclesNeverOverlap() =
        runTest {
            val coordinator = SyncCoordinator()
            var active = 0
            var maxActive = 0
            var runs = 0
            val gate = CompletableDeferred<Unit>()

            val block: suspend () -> Unit = {
                active++
                maxActive = maxOf(maxActive, active)
                runs++
                if (runs == 1) gate.await()
                active--
            }

            val deferreds = List(10) { async { coordinator.requestCycle(block) } }
            runCurrent()
            gate.complete(Unit)
            val results = deferreds.awaitAll()

            assertEquals(1, maxActive, "mutation cycles must never overlap")
            assertEquals(1, results.count { it }, "exactly one caller runs the cycle")
            assertEquals(9, results.count { !it }, "concurrent triggers are coalesced")
            assertTrue(runs < 10, "coalescing collapses triggers, runs=$runs")
            assertTrue(runs >= 1)
        }

    @Test
    fun triggerDuringActiveCycleRunsOnceAfterCompletionWithoutLostRequests() =
        runTest {
            val coordinator = SyncCoordinator()
            val gate = CompletableDeferred<Unit>()
            var active = 0
            var maxActive = 0
            var runs = 0

            val first =
                async {
                    coordinator.requestCycle {
                        active++
                        maxActive = maxOf(maxActive, active)
                        runs++
                        gate.await()
                        active--
                    }
                }
            runCurrent()

            val waiting =
                List(5) {
                    async {
                        coordinator.requestCycle {
                            active++
                            maxActive = maxOf(maxActive, active)
                            runs++
                            active--
                        }
                    }
                }
            runCurrent()

            gate.complete(Unit)
            val firstResult = first.await()
            val waitingResults = waiting.awaitAll()

            assertTrue(firstResult)
            assertEquals(5, waitingResults.count { !it })
            assertEquals(1, maxActive, "mutation cycles must never overlap")
            assertEquals(2, runs, "pending triggers coalesce into one additional run")
        }

    @Test
    fun triggerAtCycleCompletionBoundaryIsHandled() =
        runTest {
            val coordinator = SyncCoordinator()
            val gate = CompletableDeferred<Unit>()
            var runs = 0

            val first =
                async {
                    coordinator.requestCycle {
                        runs++
                        gate.await()
                    }
                }
            runCurrent()

            val second = async { coordinator.requestCycle { runs++ } }
            runCurrent()
            gate.complete(Unit)
            second.await()
            first.await()

            assertEquals(
                2,
                runs,
                "a trigger registered around cycle completion must not be dropped",
            )

            val third = coordinator.requestCycle { runs++ }
            assertTrue(third)
            assertEquals(3, runs)
        }

    @Test
    fun exceptionReleasesRunnerAndKeepsRegisteredPendingRequest() =
        runTest {
            supervisorScope {
                val coordinator = SyncCoordinator()
                val gate = CompletableDeferred<Unit>()
                var runs = 0

                val failing =
                    async {
                        coordinator.requestCycle {
                            runs++
                            gate.await()
                            throw IllegalStateException("boom")
                        }
                    }
                runCurrent()

                val pending = async { coordinator.requestCycle { runs++ } }
                runCurrent()

                gate.complete(Unit)
                assertFailsWith<IllegalStateException> { failing.await() }
                assertTrue(pending.await(), "pending request must run after exception")
                assertEquals(2, runs)

                assertTrue(coordinator.requestCycle { runs++ }, "coordinator accepts new requests")
                assertEquals(3, runs)
            }
        }

    @Test
    fun cancelledWaitingCallerDoesNotLeaveStaleTriggerOrBreakState() =
        runTest {
            val coordinator = SyncCoordinator()
            val gate = CompletableDeferred<Unit>()
            var runs = 0

            val active =
                async {
                    coordinator.requestCycle {
                        runs++
                        gate.await()
                    }
                }
            runCurrent()

            val cancelled = async { coordinator.requestCycle { runs++ } }
            runCurrent()
            cancelled.cancel()
            cancelled.join()

            gate.complete(Unit)
            assertTrue(active.await())
            assertEquals(1, runs, "cancelled wait must not schedule an extra cycle")

            assertTrue(coordinator.requestCycle { runs++ })
            assertEquals(2, runs)
        }

    @Test
    fun claimedFollowUpRunsEvenWhenItsWaitingCallerIsCancelled() =
        runTest {
            val coordinator = SyncCoordinator()
            val firstGate = CompletableDeferred<Unit>()
            val followUpStarted = CompletableDeferred<Unit>()
            val followUpGate = CompletableDeferred<Unit>()
            var runs = 0

            val active =
                async {
                    coordinator.requestCycle {
                        runs++
                        if (runs == 1) firstGate.await()
                        if (runs == 2) {
                            followUpStarted.complete(Unit)
                            followUpGate.await()
                        }
                    }
                }
            runCurrent()
            val waiting =
                async {
                    coordinator.requestCycle {
                        error(
                            "runner callback must not replace active callback",
                        )
                    }
                }
            runCurrent()

            firstGate.complete(Unit)
            followUpStarted.await()
            waiting.cancelAndJoin()
            followUpGate.complete(Unit)

            assertTrue(active.await())
            assertEquals(2, runs)
            assertTrue(coordinator.requestCycle { runs++ })
            assertEquals(3, runs)
        }
}

class SyncEngineTest {
    @Test
    fun wallClockJumpsDoNotAffectMonotonicDurationAndCycleRuns() =
        runTest {
            val wall = MutableWallClock(nowMillis = 1_000_000L, jumpsPerCall = 3_600_000L)
            val mono = MutableMonotonicClock(nowNanosValue = 0L, stepPerCall = 1_000L)

            val storage = InMemoryStorage()
            storage.seedOutbox(outboxRecord("P1"))
            storage.seedShadow(shadowRecord(inFlightPatchId = "P1"))

            val transport = InMemoryTransport()
            transport.pushResult = PushBatchResult(listOf(PushOutcome.Accepted("P1", 1L)))
            transport.pullPages.add(PullPage(emptyList(), null, false))

            val store =
                InMemoryCursorStore(
                    liveLease = TestLease("inc-1"),
                    initialCursor = SyncCursor("c0"),
                )
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            val diagnostics = RecordingDiagnostics()
            val scopeProvider = InMemoryScopeProvider(testScope)

            val pushPhase = PushPhase(transport, storage, store, wall)
            val pullPhase = PullPhase(transport, store, applier, storage, wall)
            val engine =
                SyncEngine(
                    scopeProvider = scopeProvider,
                    pushPhase = pushPhase,
                    pullPhase = pullPhase,
                    monotonicClock = mono,
                    diagnostics = diagnostics,
                )

            val result = engine.requestSync()

            assertTrue(result is SyncCycleResult.Ran)
            val ran = result as SyncCycleResult.Ran
            assertNotNull(ran.push)
            assertNotNull(ran.pull)
            assertEquals(PullStatus.COMMITTED, ran.pull.status)

            // Monotonic duration is tiny even though the wall clock jumped by hours.
            assertNotNull(ran.durationNanos)
            assertTrue(ran.durationNanos < 1_000_000_000L, "duration was ${ran.durationNanos}")

            // The engine emits a start and an end event for the cycle; the end
            // event carries the outcome and the measured duration.
            val cycleEvent =
                diagnostics.events.single {
                    it.stage == SyncDiagnosticStage.CYCLE &&
                        it.outcome == SyncDiagnosticOutcome.SUCCEEDED
                }
            assertEquals(ran.durationNanos, cycleEvent.durationNanos)

            // The push used the wall clock for its claim timestamp (persisted time source).
            assertTrue(transport.pushCalls.isNotEmpty())
        }

    @Test
    fun noActiveScopeReturnsNoScopeAndDoesNothing() =
        runTest {
            val transport = InMemoryTransport()
            val storage = InMemoryStorage()
            val store = InMemoryCursorStore(liveLease = TestLease("inc-1"))
            val applier = InMemoryApplier()
            val engine =
                SyncEngine(
                    scopeProvider = InMemoryScopeProvider(null),
                    pushPhase = PushPhase(transport, storage, store, MutableWallClock()),
                    pullPhase = PullPhase(transport, store, applier, storage, MutableWallClock()),
                )

            val result = engine.requestSync()

            assertEquals(SyncCycleResult.NoScope, result)
            assertTrue(transport.pushCalls.isEmpty())
            assertEquals(0, store.captureCount)
        }

    @Test
    fun liveScopeWithoutStoredCursorStartsPullFromInitialPosition() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullPages.add(PullPage(emptyList(), null, hasMore = false))
            val store = InMemoryCursorStore(liveLease = TestLease("new-incarnation"))
            val engine =
                SyncEngine(
                    scopeProvider = InMemoryScopeProvider(testScope),
                    pushPhase = PushPhase(transport, InMemoryStorage(), store, MutableWallClock()),
                    pullPhase =
                        PullPhase(
                            transport,
                            store,
                            InMemoryApplier(),
                            InMemoryStorage(),
                            MutableWallClock(),
                        ),
                )

            val result = assertNotNull(engine.requestSync() as? SyncCycleResult.Ran)

            assertEquals(PullStatus.COMMITTED, assertNotNull(result.pull).status)
            assertEquals(null, transport.pullCalls.single().first)
            assertEquals(0, store.commitCount)
        }

    @Test
    fun deletedScopeWithoutLeaseCannotBeTreatedAsNewEmptyScope() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = null)
            val diagnostics = RecordingDiagnostics()
            val engine =
                SyncEngine(
                    scopeProvider = InMemoryScopeProvider(testScope),
                    pushPhase = PushPhase(transport, InMemoryStorage(), store, MutableWallClock()),
                    pullPhase =
                        PullPhase(
                            transport,
                            store,
                            InMemoryApplier(),
                            InMemoryStorage(),
                            MutableWallClock(),
                        ),
                    diagnostics = diagnostics,
                )

            val result = assertNotNull(engine.requestSync() as? SyncCycleResult.Ran)

            assertEquals(PullStatus.SCOPE_GONE, assertNotNull(result.pull).status)
            assertTrue(transport.pullCalls.isEmpty())
            assertTrue(
                diagnostics.events.any {
                    it.stage == SyncDiagnosticStage.CYCLE &&
                        it.outcome == SyncDiagnosticOutcome.FAILED &&
                        it.reasonCode == SyncDiagnosticReasons.NO_LIVE_LEASE
                },
            )
        }

    @Test
    fun scopeDisappearingAfterPushReturnsPushAndReportsScopeGone() =
        runTest {
            val storage = InMemoryStorage()
            storage.seedOutbox(outboxRecord("P1"))
            storage.seedShadow(shadowRecord(inFlightPatchId = "P1"))
            val scopeProvider = InMemoryScopeProvider(testScope)
            val transport = InMemoryTransport()
            transport.pushHandler = {
                scopeProvider.current = null
                PushBatchResult(listOf(PushOutcome.Accepted("P1", 1L)))
            }
            val diagnostics = RecordingDiagnostics()
            val store = InMemoryCursorStore(liveLease = TestLease("inc-1"))
            val engine =
                SyncEngine(
                    scopeProvider,
                    PushPhase(transport, storage, store, MutableWallClock()),
                    PullPhase(transport, store, InMemoryApplier(), storage, MutableWallClock()),
                    diagnostics = diagnostics,
                )

            val result = assertNotNull(engine.requestSync() as? SyncCycleResult.Ran)

            assertEquals(1, assertNotNull(result.push).accepted)
            assertNull(result.pull)
            assertTrue(
                diagnostics.events.any {
                    it.stage == SyncDiagnosticStage.CYCLE &&
                        it.outcome == SyncDiagnosticOutcome.FAILED &&
                        it.reasonCode == SyncDiagnosticReasons.SCOPE_GONE
                },
            )
            assertTrue(transport.pullCalls.isEmpty())
        }

    @Test
    fun scopeChangingAfterPushReturnsPushAndReportsChangedScope() =
        runTest {
            val nextScope = SyncScope("owner-next", "profile-next")
            val storage = InMemoryStorage()
            storage.seedOutbox(outboxRecord("P1"))
            storage.seedShadow(shadowRecord(inFlightPatchId = "P1"))
            val scopeProvider = InMemoryScopeProvider(testScope)
            val transport = InMemoryTransport()
            transport.pushHandler = {
                scopeProvider.current = nextScope
                PushBatchResult(listOf(PushOutcome.Accepted("P1", 1L)))
            }
            val diagnostics = RecordingDiagnostics()
            val store = InMemoryCursorStore(liveLease = TestLease("inc-1"))
            val engine =
                SyncEngine(
                    scopeProvider,
                    PushPhase(transport, storage, store, MutableWallClock()),
                    PullPhase(transport, store, InMemoryApplier(), storage, MutableWallClock()),
                    diagnostics = diagnostics,
                )

            val result = assertNotNull(engine.requestSync() as? SyncCycleResult.Ran)

            assertEquals(1, assertNotNull(result.push).accepted)
            assertNull(result.pull)
            assertTrue(
                diagnostics.events.any {
                    it.stage == SyncDiagnosticStage.CYCLE &&
                        it.outcome == SyncDiagnosticOutcome.SKIPPED &&
                        it.reasonCode == SyncDiagnosticReasons.SCOPE_CHANGED
                },
            )
            assertTrue(transport.pullCalls.isEmpty())
        }

    @Test
    fun scopeSwitchDuringActiveCycleRunsNewScopeAfterCurrentCycle() =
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
            val scopeProvider = InMemoryScopeProvider(testScope)
            val engine =
                SyncEngine(
                    scopeProvider = scopeProvider,
                    pushPhase = PushPhase(transport, storage, store, MutableWallClock()),
                    pullPhase = PullPhase(transport, store, applier, storage, MutableWallClock()),
                )

            val first = async { engine.requestSync() }
            runCurrent()
            assertEquals(
                listOf(listOf("P1")),
                transport.pushCalls.map { call -> call.map { it.patch.patchId } },
            )

            scopeProvider.current = otherScope
            val second = async { engine.requestSync() }
            runCurrent()
            assertEquals(1, transport.pushCalls.size)

            gate.complete(Unit)
            val firstResult = first.await()
            val secondResult = second.await()

            assertTrue(firstResult is SyncCycleResult.Ran)
            assertTrue(secondResult is SyncCycleResult.Ran)
            assertEquals(
                listOf(listOf("P1"), listOf("P2")),
                transport.pushCalls.map { call -> call.map { it.patch.patchId } },
            )
            assertTrue("P1" !in storage.outbox)
            assertTrue("P2" !in storage.outbox)
        }

    @Test
    fun stalePendingScopeIsSupersededByNewScopeRequest() =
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
            val scopeProvider = InMemoryScopeProvider(testScope)
            val engine =
                SyncEngine(
                    scopeProvider = scopeProvider,
                    pushPhase = PushPhase(transport, storage, store, MutableWallClock()),
                    pullPhase = PullPhase(transport, store, applier, storage, MutableWallClock()),
                )

            val first = async { engine.requestSync() }
            runCurrent()

            val stale = async { engine.requestSync() }
            runCurrent()

            scopeProvider.current = otherScope
            val current = async { engine.requestSync() }
            runCurrent()

            gate.complete(Unit)
            val firstResult = first.await()
            val staleResult = stale.await()
            val currentResult = current.await()

            assertTrue(firstResult is SyncCycleResult.Ran)
            assertEquals(SyncCycleResult.Coalesced, staleResult)
            assertTrue(currentResult is SyncCycleResult.Ran)
            assertEquals(
                listOf(listOf("P1"), listOf("P2")),
                transport.pushCalls.map { call -> call.map { it.patch.patchId } },
            )
        }

    @Test
    fun diagnosticsFailureDoesNotChangeSuccessfulCycleResult() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            transport.pullPages.add(PullPage(emptyList(), null, false))
            val store = InMemoryCursorStore(liveLease = TestLease("inc-1"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            var recordCalls = 0
            val diagnostics =
                object : SyncDiagnostics {
                    override fun record(event: SyncDiagnosticEvent) {
                        recordCalls++
                        throw IllegalStateException("diagnostics failed")
                    }
                }
            val engine =
                SyncEngine(
                    scopeProvider = InMemoryScopeProvider(testScope),
                    pushPhase = PushPhase(transport, storage, store, MutableWallClock()),
                    pullPhase = PullPhase(transport, store, applier, storage, MutableWallClock()),
                    diagnostics = diagnostics,
                )

            val result = engine.requestSync()

            assertTrue(result is SyncCycleResult.Ran)
            val ran = result as SyncCycleResult.Ran
            assertNotNull(ran.push)
            assertNotNull(ran.pull)
            assertEquals(PullStatus.COMMITTED, ran.pull.status)
            // The engine and its phases report every boundary they own, and the
            // failing observer sees all of them; none of them changes the result.
            assertTrue(recordCalls > 1, "the observer was called ${'$'}recordCalls times")
            assertEquals(1, transport.pullCalls.size)
        }

    @Test
    fun diagnosticsFailureDoesNotMaskEngineFailure() =
        runTest {
            val storage = InMemoryStorage()
            storage.seedOutbox(outboxRecord("P1"))
            storage.seedShadow(shadowRecord(inFlightPatchId = "P1"))
            val transport = InMemoryTransport()
            transport.pushResult = PushBatchResult(listOf(PushOutcome.Accepted("P1", 10L)))
            val primaryFailure = IllegalStateException("settlement failed")
            storage.settleException = primaryFailure
            var recordCalls = 0
            val diagnostics =
                object : SyncDiagnostics {
                    override fun record(event: SyncDiagnosticEvent) {
                        recordCalls++
                        throw IllegalStateException("diagnostics failed")
                    }
                }
            val store = InMemoryCursorStore(liveLease = TestLease("inc-1"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            val engine =
                SyncEngine(
                    scopeProvider = InMemoryScopeProvider(testScope),
                    pushPhase = PushPhase(transport, storage, store, MutableWallClock()),
                    pullPhase = PullPhase(transport, store, applier, storage, MutableWallClock()),
                    diagnostics = diagnostics,
                )

            val thrown =
                assertFailsWith<IllegalStateException> {
                    engine.requestSync()
                }

            assertTrue(thrown === primaryFailure)
            // The observer is called during the cycle and its own failure is
            // isolated: the settlement failure is still the one that propagates.
            assertTrue(recordCalls > 0, "the observer was called ${'$'}recordCalls times")
            assertTrue("P1" in storage.outbox)
            assertTrue(storage.releaseCalls.isNotEmpty())
        }

    @Test
    fun scopeChangeWhileWaitingForRunnerSkipsOldScopeAndAllowsNewScopeCycle() =
        runTest {
            val newScope = SyncScope("owner-3", "profile-3")
            val lease1 = TestLease("inc-1")
            val lease2 = TestLease("inc-2")
            val storage = InMemoryStorage()
            storage.seedOutbox(
                outboxRecord("P-active", scope = otherScope, documentId = "doc-active"),
            )
            storage.seedShadow(
                shadowRecord(
                    scope = otherScope,
                    documentId = "doc-active",
                    inFlightPatchId = "P-active",
                ),
            )
            storage.seedOutbox(outboxRecord("P-old", scope = testScope, documentId = "doc-old"))
            storage.seedShadow(
                shadowRecord(
                    scope = testScope,
                    documentId = "doc-old",
                    inFlightPatchId = "P-old",
                ),
            )
            storage.seedOutbox(outboxRecord("P-new", scope = newScope, documentId = "doc-new"))
            storage.seedShadow(
                shadowRecord(
                    scope = newScope,
                    documentId = "doc-new",
                    inFlightPatchId = "P-new",
                ),
            )

            val store = InMemoryCursorStore(liveLease = lease1)
            val gate = CompletableDeferred<Unit>()
            val transport = InMemoryTransport()
            transport.pushGate = gate
            transport.liveLease = lease1
            transport.pushHandler = { patches ->
                PushBatchResult(patches.map { PushOutcome.Accepted(it.patch.patchId, 1L) })
            }
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            val scopeProvider = InMemoryScopeProvider(otherScope)
            val engine =
                SyncEngine(
                    scopeProvider = scopeProvider,
                    pushPhase = PushPhase(transport, storage, store, MutableWallClock()),
                    pullPhase = PullPhase(transport, store, applier, storage, MutableWallClock()),
                )

            val active = async { engine.requestSync() }
            runCurrent()
            assertEquals(
                listOf(listOf("P-active")),
                transport.pushCalls.map { call -> call.map { it.patch.patchId } },
            )

            scopeProvider.current = testScope
            val oldScopeRequest = async { engine.requestSync() }
            runCurrent()

            scopeProvider.current = newScope
            store.liveLease = lease2
            gate.complete(Unit)
            val activeResult = active.await()
            val oldResult = oldScopeRequest.await()

            assertTrue(activeResult is SyncCycleResult.Ran)
            assertEquals(SyncCycleResult.Coalesced, oldResult)
            assertEquals(
                listOf(listOf("P-active")),
                transport.pushCalls.map { call -> call.map { it.patch.patchId } },
            )
            assertTrue("P-active" in storage.outbox)
            assertTrue("P-old" in storage.outbox)
            assertTrue("P-active" !in storage.claimed)
            assertTrue("P-old" !in storage.claimed)
            assertTrue("P-new" in storage.outbox)

            val gate2 = CompletableDeferred<Unit>()
            transport.pushGate = gate2
            transport.liveLease = lease2
            val newRequests = List(3) { async { engine.requestSync() } }
            runCurrent()
            assertTrue("P-new" in storage.claimed)
            gate2.complete(Unit)
            val newResults = newRequests.awaitAll()

            assertEquals(1, newResults.count { it is SyncCycleResult.Ran })
            assertEquals(2, newResults.count { it == SyncCycleResult.Coalesced })
            assertEquals(
                listOf(listOf("P-active"), listOf("P-new")),
                transport.pushCalls.map { call -> call.map { it.patch.patchId } },
            )
            assertTrue("P-new" !in storage.outbox)
            assertTrue("P-active" in storage.outbox)
            assertTrue("P-old" in storage.outbox)
        }

    @Test
    fun diagnosticsAssertionErrorIsNotSuppressedByEngine() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            transport.pullPages.add(PullPage(emptyList(), null, false))
            val store = InMemoryCursorStore(liveLease = TestLease("inc-1"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            val observerFailure = AssertionError("diagnostics assertion")
            var recordCalls = 0
            val diagnostics =
                object : SyncDiagnostics {
                    override fun record(event: SyncDiagnosticEvent) {
                        recordCalls++
                        throw observerFailure
                    }
                }
            val engine =
                SyncEngine(
                    scopeProvider = InMemoryScopeProvider(testScope),
                    pushPhase = PushPhase(transport, storage, store, MutableWallClock()),
                    pullPhase = PullPhase(transport, store, applier, storage, MutableWallClock()),
                    diagnostics = diagnostics,
                )

            val thrown =
                assertFailsWith<AssertionError> {
                    engine.requestSync()
                }

            // A fatal observer failure is not suppressed: it aborts the cycle at
            // the first event, before any transport call.
            assertTrue(thrown === observerFailure)
            assertEquals(1, recordCalls)
            assertEquals(0, transport.pullCalls.size)
        }
}
