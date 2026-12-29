package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.ApplyOutcome
import io.github.gazon1.syncengine.contract.HlcTimestamp
import io.github.gazon1.syncengine.contract.PullPage
import io.github.gazon1.syncengine.contract.PushBatchResult
import io.github.gazon1.syncengine.contract.PushOutcome
import io.github.gazon1.syncengine.contract.SyncCursor
import io.github.gazon1.syncengine.contract.SyncDiagnosticEvent
import io.github.gazon1.syncengine.contract.SyncDiagnosticOutcome
import io.github.gazon1.syncengine.contract.SyncDiagnosticStage
import io.github.gazon1.syncengine.contract.SyncDiagnostics
import io.github.gazon1.syncengine.contract.SyncValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The diagnostics seam and the two clocks of the engine.
 *
 * The tests below prove that the events are emitted by the stages that own the
 * boundary, that one cycle id correlates them, that the identifiers of the
 * patch and of the event are present where the stage has them, that the
 * observer cannot change the outcome of the synchronization, and that no event
 * carries a credential, an owner identifier or a document payload.
 */
class DiagnosticsAndTimeTest {
    @Test
    fun theEngineReasonCodeCatalogueIsExplicitAndClosed() {
        assertEquals(
            setOf(
                "coalesced",
                "no-scope",
                "scope-changed",
                "scope-gone",
                "stale-lease",
                "no-live-lease",
                "cancelled",
                "cycle-failure",
                "no-pending-work",
                "transport-failure",
                "protocol-failure:missing-response",
                "protocol-failure:unknown-patch-id",
                "missing-response",
                "accepted",
                "conflict",
                "terminal-rejection",
                "retryable-failure",
                "delivery-unknown",
                "dead-letter:retry-budget-exhausted",
                "dead-letter:terminal-outbound-rejection",
                "dead-letter:unreadable-inbound",
                "pull-failure",
                "invalid-page:has-more-without-next-cursor",
                "invalid-page:no-cursor-progress",
                "invalid-page:events-without-next-cursor",
                "page-limit-reached",
                "commit-failure",
                "settlement-failure",
                "apply-failure",
                "claim-failure",
                "applied",
                "skipped",
                "superseded",
                "corrupt",
                "unsupported",
            ),
            SyncDiagnosticReasons.ALL,
        )
    }

    @Test
    fun normalCycleCompletionDoesNotTurnAPullHoldIntoReplicationSuccess() =
        runTest {
            val cycle = cycleWithWork()
            cycle.transport.pullPages.clear()
            cycle.transport.pullPages.add(PullPage(emptyList(), null, hasMore = true))

            val result = engine(cycle).requestSync() as SyncCycleResult.Ran

            assertEquals(PullStatus.HELD, result.pull?.status)
            val cycleTerminal =
                cycle.diagnostics.events.single {
                    it.stage == SyncDiagnosticStage.CYCLE &&
                        it.outcome != SyncDiagnosticOutcome.STARTED
                }
            assertEquals(SyncDiagnosticOutcome.SUCCEEDED, cycleTerminal.outcome)
            val pullTerminal =
                cycle.diagnostics.events.single {
                    it.stage == SyncDiagnosticStage.PULL &&
                        it.outcome != SyncDiagnosticOutcome.STARTED
                }
            assertEquals(SyncDiagnosticOutcome.HELD, pullTerminal.outcome)
            assertEquals("invalid-page:has-more-without-next-cursor", pullTerminal.reasonCode)
        }

    private val lease = TestLease("incarnation-1")

    private class Cycle(
        val diagnostics: RecordingDiagnostics,
        val transport: InMemoryTransport,
        val storage: InMemoryStorage,
        val store: InMemoryCursorStore,
        val applier: InMemoryApplier,
        val wall: MutableWallClock,
        val monotonic: MutableMonotonicClock,
    )

    private fun cycleWithWork(
        wall: MutableWallClock = MutableWallClock(),
        monotonic: MutableMonotonicClock = MutableMonotonicClock(),
    ): Cycle {
        val storage = InMemoryStorage()
        storage.seedOutbox(outboxRecord("P1"))
        storage.seedShadow(shadowRecord(inFlightPatchId = "P1"))
        val transport = InMemoryTransport()
        transport.pushResult = PushBatchResult(listOf(PushOutcome.Accepted("P1", 1L)))
        transport.pullPages.add(
            PullPage(listOf(testEvent("e1")), SyncCursor("c1"), false),
        )
        val store = InMemoryCursorStore(liveLease = TestLease("incarnation-1"))
        return Cycle(
            RecordingDiagnostics(),
            transport,
            storage,
            store,
            InMemoryApplier(outcome = ApplyOutcome.Applied),
            wall,
            monotonic,
        )
    }

    private fun engine(
        cycle: Cycle,
        diagnostics: SyncDiagnostics = cycle.diagnostics,
    ) = SyncEngine(
        scopeProvider = InMemoryScopeProvider(testScope),
        pushPhase =
            PushPhase(
                cycle.transport,
                cycle.storage,
                cycle.store,
                cycle.wall,
                diagnostics = diagnostics,
                monotonicClock = cycle.monotonic,
            ),
        pullPhase =
            PullPhase(
                cycle.transport,
                cycle.store,
                cycle.applier,
                cycle.storage,
                cycle.wall,
                diagnostics = diagnostics,
                monotonicClock = cycle.monotonic,
            ),
        monotonicClock = cycle.monotonic,
        diagnostics = diagnostics,
    )

    @Test
    fun oneCycleIdCorrelatesTheCoordinatorThePushAndThePullEvents() =
        runTest {
            val cycle = cycleWithWork()

            engine(cycle).requestSync()

            val events = cycle.diagnostics.events
            assertTrue(events.isNotEmpty())
            val cycleIds = events.mapNotNull { it.cycleId }.toSet()
            assertEquals(1, cycleIds.size, "the cycle id differs between the stages: $events")
            val stages = events.map { it.stage }.toSet()
            for (
            expected in
            listOf(
                SyncDiagnosticStage.COORDINATION,
                SyncDiagnosticStage.CYCLE,
                SyncDiagnosticStage.CLAIM,
                SyncDiagnosticStage.PUSH,
                SyncDiagnosticStage.SETTLE,
                SyncDiagnosticStage.PULL,
                SyncDiagnosticStage.APPLY,
                SyncDiagnosticStage.COMMIT,
            )
            ) {
                assertTrue(expected in stages, "the stage $expected reported nothing: $stages")
            }
        }

    @Test
    fun thePushEventsCarryThePatchIdentityAndThePullEventsCarryTheEventIdentity() =
        runTest {
            val cycle = cycleWithWork()

            engine(cycle).requestSync()

            val events = cycle.diagnostics.events
            val pushEvents = events.filter { it.stage == SyncDiagnosticStage.PUSH }
            assertTrue(pushEvents.isNotEmpty())
            assertTrue(
                pushEvents.any { it.operationId == "P1" },
                "no push event carries the patch identity: $pushEvents",
            )
            val applyEvents = events.filter { it.stage == SyncDiagnosticStage.APPLY }
            assertTrue(applyEvents.isNotEmpty())
            assertTrue(
                applyEvents.any { it.operationId == "e1" },
                "no apply event carries the event identity: $applyEvents",
            )
            // The cycle itself has no operation identity: there is no single
            // patch or event the cycle is about.
            val cycleEvents = events.filter { it.stage == SyncDiagnosticStage.CYCLE }
            assertTrue(cycleEvents.all { it.operationId == null }, "$cycleEvents")
        }

    @Test
    fun thePushReportsTheSettlementOfEveryPatchAndTheDeadLetterOfAFailedOne() =
        runTest {
            val cycle = cycleWithWork()
            cycle.transport.pushResult =
                PushBatchResult(
                    listOf(
                        PushOutcome.Accepted("P1", 1L),
                        PushOutcome.TerminalRejected("P2", "rejected-by-server"),
                    ),
                )
            cycle.storage.seedOutbox(outboxRecord("P2", documentId = "doc-2"))
            cycle.storage.seedShadow(
                shadowRecord(documentId = "doc-2", inFlightPatchId = "P2"),
            )

            engine(cycle).requestSync()

            val events = cycle.diagnostics.events
            val accepted =
                events.single {
                    it.stage == SyncDiagnosticStage.PUSH &&
                        it.outcome == SyncDiagnosticOutcome.SUCCEEDED &&
                        it.operationId == "P1"
                }
            assertEquals("accepted", accepted.reasonCode)
            val rejected =
                events.single {
                    it.stage == SyncDiagnosticStage.PUSH &&
                        it.outcome == SyncDiagnosticOutcome.FAILED &&
                        it.operationId == "P2"
                }
            assertEquals("terminal-rejection", rejected.reasonCode)
            val deadLetter =
                events.single {
                    it.stage == SyncDiagnosticStage.SETTLE &&
                        it.outcome == SyncDiagnosticOutcome.SUCCEEDED &&
                        it.operationId == "P2"
                }
            assertEquals("dead-letter:terminal-outbound-rejection", deadLetter.reasonCode)
        }

    @Test
    fun anObserverFailureBeforeAndAfterASuccessfulOperationDoesNotChangeTheResult() =
        runTest {
            val cycle = cycleWithWork()
            val failing =
                object : SyncDiagnostics {
                    override fun record(event: SyncDiagnosticEvent): Unit =
                        throw IllegalStateException("diagnostics failed")
                }

            val result = engine(cycle, failing).requestSync()

            assertTrue(result is SyncCycleResult.Ran)
            val ran = result as SyncCycleResult.Ran
            assertNotNull(ran.push)
            assertNotNull(ran.pull)
            assertEquals(PullStatus.COMMITTED, ran.pull.status)
            // The work itself is untouched by the failing observer.
            assertEquals(1, cycle.transport.pushCalls.size)
            assertEquals(1, cycle.transport.pullCalls.size)
            assertEquals(1, cycle.store.commitCount)
            assertTrue("P1" !in cycle.storage.outbox)
        }

    @Test
    fun anObserverFailureDuringASyncFailureDoesNotMaskTheOriginalFailure() =
        runTest {
            val cycle = cycleWithWork()
            val primaryFailure = IllegalStateException("settlement failed")
            cycle.storage.settleException = primaryFailure
            val failing =
                object : SyncDiagnostics {
                    override fun record(event: SyncDiagnosticEvent): Unit =
                        throw IllegalStateException("diagnostics failed")
                }

            val thrown =
                kotlin.test.assertFailsWith<IllegalStateException> {
                    engine(cycle, failing).requestSync()
                }

            assertTrue(thrown === primaryFailure)
        }

    @Test
    fun anOrdinaryFailureOfTheCycleIsReportedAsAFailedCycle() =
        runTest {
            val cycle = cycleWithWork()
            val primaryFailure = IllegalStateException("settlement failed")
            cycle.storage.settleException = primaryFailure

            val thrown =
                kotlin.test.assertFailsWith<IllegalStateException> {
                    engine(cycle).requestSync()
                }

            // The original throwable leaves the engine: it is neither wrapped nor replaced.
            assertTrue(thrown === primaryFailure, "the engine replaced the original failure")
            val end = cycleEndEvent(cycle)
            assertEquals(
                SyncDiagnosticOutcome.FAILED,
                end.outcome,
                "the failed cycle was reported as $end",
            )
            // The reason code is stable and carries no text of the throwable.
            assertEquals("cycle-failure", end.reasonCode)
        }

    @Test
    fun aSuccessfulCycleIsReportedAsASucceededCycle() =
        runTest {
            val cycle = cycleWithWork()

            engine(cycle).requestSync()

            val end = cycleEndEvent(cycle)
            assertEquals(
                SyncDiagnosticOutcome.SUCCEEDED,
                end.outcome,
                "the successful cycle was reported as $end",
            )
        }

    @Test
    fun aCancelledCycleIsReportedAsACancelledCycle() =
        runTest {
            val cycle = cycleWithWork()
            val cancellation = CancellationException("cancelled")
            cycle.storage.settleException = cancellation

            val thrown =
                kotlin.test.assertFailsWith<CancellationException> {
                    engine(cycle).requestSync()
                }

            assertTrue(thrown === cancellation, "the engine replaced the cancellation")
            val end = cycleEndEvent(cycle)
            assertEquals(
                SyncDiagnosticOutcome.CANCELLED,
                end.outcome,
                "the cancelled cycle was reported as $end",
            )
            assertEquals("cancelled", end.reasonCode)
        }

    /** The single event that closes the cycle: the start event has the outcome STARTED. */
    private fun cycleEndEvent(cycle: Cycle): SyncDiagnosticEvent =
        cycle.diagnostics.events.single {
            it.stage == SyncDiagnosticStage.CYCLE &&
                it.outcome != SyncDiagnosticOutcome.STARTED
        }

    @Test
    fun noEventCarriesCredentialsOwnerIdentifiersOrPayloads() =
        runTest {
            val cycle = cycleWithWork()
            val secretPayload =
                SyncValue.ObjectValue(
                    mapOf("title" to SyncValue.Text("top-secret")),
                )
            cycle.applier.outcome = ApplyOutcome.Corrupt("unreadable-payload")
            cycle.transport.pullPages.clear()
            cycle.transport.pullPages.add(
                PullPage(listOf(testEvent("e1", payload = secretPayload)), SyncCursor("c1"), false),
            )

            engine(cycle).requestSync()

            val forbidden = listOf("owner-1", "doc-1", "top-secret", "profile-1", "Bearer ")
            for (event in cycle.diagnostics.events) {
                val rendered =
                    listOf(event.cycleId, event.operationId, event.reasonCode)
                        .filterNotNull()
                        .joinToString("|")
                for (secret in forbidden) {
                    assertFalse(
                        rendered.contains(secret),
                        "the event $event carries the sensitive text $secret",
                    )
                }
            }
        }

    @Test
    fun aWallClockRollbackNeverProducesANegativeDuration() =
        runTest {
            val wall = MutableWallClock(nowMillis = 1_000_000L, jumpsPerCall = -3_600_000L)
            val monotonic = MutableMonotonicClock(nowNanosValue = 0L, stepPerCall = 1_000L)
            val cycle = cycleWithWork(wall = wall, monotonic = monotonic)

            val result = engine(cycle).requestSync()

            assertTrue(result is SyncCycleResult.Ran)
            val ran = result as SyncCycleResult.Ran
            assertNotNull(ran.durationNanos)
            assertTrue(ran.durationNanos >= 0L, "the duration was ${ran.durationNanos}")
            for (event in cycle.diagnostics.events) {
                val duration = event.durationNanos
                if (duration != null) {
                    assertTrue(duration >= 0L, "the event $event carries a negative duration")
                }
            }
            for (stage in listOf(
                SyncDiagnosticStage.CLAIM,
                SyncDiagnosticStage.FETCH,
                SyncDiagnosticStage.VALIDATE,
                SyncDiagnosticStage.APPLY,
                SyncDiagnosticStage.COMMIT,
            )) {
                assertTrue(
                    cycle.diagnostics.events.any {
                        it.stage == stage &&
                            it.durationNanos != null
                    },
                    "no monotonic duration was reported for $stage",
                )
            }
            for (stage in listOf(SyncDiagnosticStage.PUSH, SyncDiagnosticStage.PULL)) {
                assertEquals(
                    1,
                    cycle.diagnostics.events.count {
                        it.stage == stage && it.operationId == null &&
                            it.outcome != SyncDiagnosticOutcome.STARTED
                    },
                    "aggregate $stage must have exactly one terminal event",
                )
            }
        }

    @Test
    fun theElapsedDurationComesFromTheMonotonicClockOnly() =
        runTest {
            val wall = MutableWallClock(nowMillis = 1_000_000L, jumpsPerCall = 3_600_000L)
            val monotonic = MutableMonotonicClock(nowNanosValue = 0L, stepPerCall = 1_000L)
            val cycle = cycleWithWork(wall = wall, monotonic = monotonic)

            val result = engine(cycle).requestSync()

            assertTrue(result is SyncCycleResult.Ran)
            val ran = result as SyncCycleResult.Ran
            assertNotNull(ran.durationNanos)
            // The wall clock jumped by hours, the measured duration did not.
            assertTrue(ran.durationNanos < 1_000_000_000L, "the duration was ${ran.durationNanos}")
            // The persisted timestamps use the wall clock, not the monotonic one.
            val deadLetter = cycle.storage.deadLetters.firstOrNull()
            assertEquals(null, deadLetter)
            assertTrue(wall.nowMillis > 1_000_000L)
        }

    @Test
    fun theHlcClockIsReadyAfterOneLoadAndNeverLosesALogicalIncrement() =
        runTest {
            val store = InMemoryHlcStore()
            val wall = MutableWallClock(nowMillis = 5_000L)
            val engine = HlcEngine("node-1", store, wall)

            engine.awaitReady()
            engine.awaitReady()

            val first = engine.tick()
            val second = engine.tick()

            assertEquals(HlcTimestamp(5_000L, 0L, "node-1"), first)
            assertEquals(HlcTimestamp(5_000L, 1L, "node-1"), second)
            assertEquals(1, store.saveCount - 1)
        }
}
