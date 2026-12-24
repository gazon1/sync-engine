package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.ApplyOutcome
import io.github.gazon1.syncengine.contract.PullPage
import io.github.gazon1.syncengine.contract.PushBatchResult
import io.github.gazon1.syncengine.contract.PushOutcome
import io.github.gazon1.syncengine.contract.SyncCursor
import io.github.gazon1.syncengine.contract.SyncDiagnosticOutcome
import io.github.gazon1.syncengine.contract.SyncDiagnosticStage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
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

            val pushPhase = PushPhase(transport, storage, wall)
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

            val cycleEvent = diagnostics.events.single { it.stage == SyncDiagnosticStage.CYCLE }
            assertEquals(SyncDiagnosticOutcome.SUCCEEDED, cycleEvent.outcome)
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
                    pushPhase = PushPhase(transport, storage, MutableWallClock()),
                    pullPhase = PullPhase(transport, store, applier, storage, MutableWallClock()),
                )

            val result = engine.requestSync()

            assertEquals(SyncCycleResult.NoScope, result)
            assertTrue(transport.pushCalls.isEmpty())
            assertEquals(0, store.captureCount)
        }
}
