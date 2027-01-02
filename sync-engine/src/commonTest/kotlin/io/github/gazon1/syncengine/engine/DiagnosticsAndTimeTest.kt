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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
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
                "claim-release-failure",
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
        diagnostics: SyncDiagnostics? = cycle.diagnostics,
        maxPullPages: Int = 100,
        useMonotonicClock: Boolean = true,
    ) = SyncEngine(
        scopeProvider = InMemoryScopeProvider(testScope),
        pushPhase =
            PushPhase(
                cycle.transport,
                cycle.storage,
                cycle.store,
                cycle.wall,
                diagnostics = diagnostics,
                monotonicClock = cycle.monotonic.takeIf { useMonotonicClock },
            ),
        pullPhase =
            PullPhase(
                cycle.transport,
                cycle.store,
                cycle.applier,
                cycle.storage,
                cycle.wall,
                diagnostics = diagnostics,
                monotonicClock = cycle.monotonic.takeIf { useMonotonicClock },
                maxPages = maxPullPages,
            ),
        monotonicClock = cycle.monotonic.takeIf { useMonotonicClock },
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
            assertTrue((deadLetter.durationNanos ?: -1L) > 0L)
            val acceptedSettlement =
                events.single {
                    it.stage == SyncDiagnosticStage.SETTLE &&
                        it.outcome == SyncDiagnosticOutcome.SUCCEEDED &&
                        it.operationId == "P1"
                }
            assertEquals(null, acceptedSettlement.durationNanos)
            val batchSettlement =
                events.single {
                    it.stage == SyncDiagnosticStage.SETTLE &&
                        it.outcome == SyncDiagnosticOutcome.SUCCEEDED &&
                        it.operationId == null
                }
            assertTrue((batchSettlement.durationNanos ?: -1L) > 0L)
        }

    @Test
    fun successfulPushReportsClaimTransportBatchAndAggregateDurations() =
        runTest {
            val cycle = cycleWithWork(monotonic = MutableMonotonicClock(stepPerCall = 10L))

            val result = engine(cycle).requestSync() as SyncCycleResult.Ran

            assertEquals(1, result.push?.accepted)
            assertDuration(cycle, SyncDiagnosticStage.CLAIM, SyncDiagnosticOutcome.SUCCEEDED)
            assertDuration(cycle, SyncDiagnosticStage.TRANSPORT, SyncDiagnosticOutcome.SUCCEEDED)
            assertDuration(cycle, SyncDiagnosticStage.SETTLE, SyncDiagnosticOutcome.SUCCEEDED)
            assertTrue(
                (
                    measuredEvent(cycle, SyncDiagnosticStage.PUSH, SyncDiagnosticOutcome.SUCCEEDED)
                        .durationNanos ?: -1L
                ) > 0L,
            )
            assertOneAggregatePushTerminal(cycle, SyncDiagnosticOutcome.SUCCEEDED)
        }

    @Test
    fun multiplePullPagesHaveIndependentFetchAndValidationDurations() =
        runTest {
            val cycle = cycleWithWork(monotonic = MutableMonotonicClock(stepPerCall = 10L))
            cycle.transport.pullPages.clear()
            cycle.transport.pullPages.add(
                PullPage(listOf(testEvent("e1")), SyncCursor("c1"), hasMore = true),
            )
            cycle.transport.pullPages.add(
                PullPage(listOf(testEvent("e2")), SyncCursor("c2"), hasMore = false),
            )

            val result = engine(cycle).requestSync() as SyncCycleResult.Ran

            assertEquals(PullStatus.COMMITTED, result.pull?.status)
            assertEquals(
                listOf(10L, 10L),
                cycle.diagnostics.events
                    .filter { it.stage == SyncDiagnosticStage.FETCH }
                    .map { it.durationNanos },
            )
            assertEquals(
                listOf(10L, 10L),
                cycle.diagnostics.events
                    .filter { it.stage == SyncDiagnosticStage.VALIDATE }
                    .map { it.durationNanos },
            )
            assertTrue(
                (
                    measuredEvent(cycle, SyncDiagnosticStage.PULL, SyncDiagnosticOutcome.SUCCEEDED)
                        .durationNanos ?: -1L
                ) > 0L,
            )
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
    fun observerFailureOnPullTerminalDoesNotChangeTheCompletedPull() =
        runTest {
            val cycle = cycleWithWork()
            val terminalPullAttempts = mutableListOf<SyncDiagnosticEvent>()
            val observer =
                object : SyncDiagnostics {
                    override fun record(event: SyncDiagnosticEvent) {
                        if (event.stage == SyncDiagnosticStage.PULL &&
                            event.outcome != SyncDiagnosticOutcome.STARTED
                        ) {
                            terminalPullAttempts += event
                            throw IllegalStateException("terminal observer failed")
                        }
                    }
                }

            val result = engine(cycle, observer).requestSync() as SyncCycleResult.Ran

            assertEquals(PullStatus.COMMITTED, result.pull?.status)
            assertEquals(1, terminalPullAttempts.size)
            assertEquals(SyncDiagnosticOutcome.SUCCEEDED, terminalPullAttempts.single().outcome)
            assertEquals(SyncCursor("c1"), cycle.store.committed)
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
    fun aFatalObserverErrorPropagatesWithoutBeingSuppressed() =
        runTest {
            val cycle = cycleWithWork()
            val fatal = AssertionError("fatal observer failure")
            var firstEvent = true
            val observer =
                object : SyncDiagnostics {
                    override fun record(event: SyncDiagnosticEvent) {
                        if (firstEvent) {
                            firstEvent = false
                            throw fatal
                        }
                    }
                }

            val thrown =
                kotlin.test.assertFailsWith<AssertionError> {
                    engine(cycle, observer).requestSync()
                }

            assertTrue(thrown === fatal)
            assertTrue(cycle.transport.pushCalls.isEmpty())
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
            val pushTerminal =
                cycle.diagnostics.events.single {
                    it.stage == SyncDiagnosticStage.PUSH &&
                        it.operationId == null &&
                        it.outcome != SyncDiagnosticOutcome.STARTED
                }
            assertEquals(SyncDiagnosticOutcome.FAILED, pushTerminal.outcome)
        }

    @Test
    fun aFailedClaimReleaseMakesTheAggregatePushFail() =
        runTest {
            val cycle = cycleWithWork()
            val releaseFailure = IllegalStateException("release failed")
            cycle.storage.releaseException = releaseFailure

            val thrown =
                kotlin.test.assertFailsWith<IllegalStateException> {
                    engine(cycle).requestSync()
                }

            assertTrue(thrown === releaseFailure)
            val aggregatePushEvents =
                cycle.diagnostics.events.filter {
                    it.stage == SyncDiagnosticStage.PUSH && it.operationId == null
                }
            assertEquals(
                1,
                aggregatePushEvents.count { it.outcome == SyncDiagnosticOutcome.STARTED },
            )
            assertEquals(
                1,
                aggregatePushEvents.count { it.outcome == SyncDiagnosticOutcome.FAILED },
            )
            assertTrue(cycle.storage.releaseCalls.isNotEmpty())
        }

    @Test
    fun aPrimaryPushFailureRemainsPrimaryWhenClaimReleaseAlsoFails() =
        runTest {
            val cycle = cycleWithWork()
            val primaryFailure = IllegalStateException("settlement failed")
            val releaseFailure = IllegalStateException("release failed")
            cycle.storage.settleException = primaryFailure
            cycle.storage.releaseException = releaseFailure

            val thrown =
                kotlin.test.assertFailsWith<IllegalStateException> {
                    engine(cycle).requestSync()
                }

            assertTrue(thrown === primaryFailure)
            assertEquals(listOf(releaseFailure), thrown.suppressedExceptions)
            val pushEvents =
                cycle.diagnostics.events.filter {
                    it.stage == SyncDiagnosticStage.PUSH && it.operationId == null
                }
            assertEquals(1, pushEvents.count { it.outcome == SyncDiagnosticOutcome.STARTED })
            assertEquals(1, pushEvents.count { it.outcome == SyncDiagnosticOutcome.FAILED })
            assertTrue("P1" in cycle.storage.outbox)
            assertTrue(cycle.storage.releaseCalls.isNotEmpty())
        }

    @Test
    fun cancellationRemainsPrimaryWhenClaimReleaseAlsoFails() =
        runTest {
            val cycle = cycleWithWork()
            val cancellation = CancellationException("cancelled during settlement")
            val releaseFailure = IllegalStateException("release failed")
            cycle.storage.settleException = cancellation
            cycle.storage.releaseException = releaseFailure

            val thrown =
                kotlin.test.assertFailsWith<CancellationException> {
                    engine(cycle).requestSync()
                }

            assertTrue(thrown === cancellation)
            assertEquals(listOf(releaseFailure), thrown.suppressedExceptions)
            val pushEvents =
                cycle.diagnostics.events.filter {
                    it.stage == SyncDiagnosticStage.PUSH && it.operationId == null
                }
            assertEquals(1, pushEvents.count { it.outcome == SyncDiagnosticOutcome.STARTED })
            assertEquals(1, pushEvents.count { it.outcome == SyncDiagnosticOutcome.CANCELLED })
            assertTrue("P1" in cycle.storage.outbox)
            assertTrue(cycle.storage.releaseCalls.isNotEmpty())
        }

    @Test
    fun cancellationDuringNonCancellableClaimReleaseIsReportedAfterCleanup() =
        runTest {
            val cycle = cycleWithWork()
            val releaseEntered = CompletableDeferred<Unit>()
            val finishRelease = CompletableDeferred<Unit>()
            val observedFailure = CompletableDeferred<Throwable>()
            cycle.storage.beforeRelease = {
                releaseEntered.complete(Unit)
                finishRelease.await()
            }

            val worker =
                launch {
                    try {
                        engine(cycle).requestSync()
                    } catch (failure: Throwable) {
                        observedFailure.complete(failure)
                    }
                }
            releaseEntered.await()
            val cancellation = CancellationException("cancelled during claim release")
            worker.cancel(cancellation)
            finishRelease.complete(Unit)
            worker.join()

            assertTrue(observedFailure.isCompleted)
            assertTrue(observedFailure.await() === cancellation)
            assertTrue(cycle.storage.claimed.isEmpty())
            assertOneAggregatePushTerminal(cycle, SyncDiagnosticOutcome.CANCELLED)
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
            val pushEvents =
                cycle.diagnostics.events.filter {
                    it.stage == SyncDiagnosticStage.PUSH && it.operationId == null
                }
            assertEquals(1, pushEvents.count { it.outcome == SyncDiagnosticOutcome.STARTED })
            assertEquals(1, pushEvents.count { it.outcome == SyncDiagnosticOutcome.SUCCEEDED })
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
            val pushEvents =
                cycle.diagnostics.events.filter {
                    it.stage == SyncDiagnosticStage.PUSH && it.operationId == null
                }
            assertEquals(1, pushEvents.count { it.outcome == SyncDiagnosticOutcome.STARTED })
            assertEquals(1, pushEvents.count { it.outcome == SyncDiagnosticOutcome.CANCELLED })
            assertTrue(cycle.storage.releaseCalls.isNotEmpty())
            assertTrue(cycle.storage.claimed.isEmpty())
            assertTrue("P1" in cycle.storage.outbox)
        }

    /** The single event that closes the cycle: the start event has the outcome STARTED. */
    private fun cycleEndEvent(cycle: Cycle): SyncDiagnosticEvent =
        cycle.diagnostics.events.single {
            it.stage == SyncDiagnosticStage.CYCLE &&
                it.outcome != SyncDiagnosticOutcome.STARTED
        }

    private fun measuredEvent(
        cycle: Cycle,
        stage: SyncDiagnosticStage,
        outcome: SyncDiagnosticOutcome,
        operationId: String? = null,
    ): SyncDiagnosticEvent =
        cycle.diagnostics.events.single {
            it.stage == stage && it.outcome == outcome && it.operationId == operationId
        }

    private fun assertDuration(
        cycle: Cycle,
        stage: SyncDiagnosticStage,
        outcome: SyncDiagnosticOutcome,
        operationId: String? = null,
        expectedNanos: Long = 10L,
    ) {
        val duration = measuredEvent(cycle, stage, outcome, operationId).durationNanos
        assertEquals(
            expectedNanos,
            duration,
            "$stage/$outcome duration should use the injected monotonic clock",
        )
        assertTrue((duration ?: -1L) >= 0L)
    }

    private fun assertOneAggregatePushTerminal(
        cycle: Cycle,
        expected: SyncDiagnosticOutcome,
    ) {
        val events =
            cycle.diagnostics.events.filter {
                it.stage == SyncDiagnosticStage.PUSH && it.operationId == null
            }
        assertEquals(1, events.count { it.outcome == SyncDiagnosticOutcome.STARTED })
        assertEquals(1, events.count { it.outcome == expected })
        assertEquals(2, events.size)
    }

    @Test
    fun failedClaimAndTransportReportExactDurations() =
        runTest {
            val claimCycle = cycleWithWork(monotonic = MutableMonotonicClock(stepPerCall = 10L))
            claimCycle.storage.claimException = IllegalStateException("claim failed")
            kotlin.test.assertFailsWith<IllegalStateException> { engine(claimCycle).requestSync() }
            assertDuration(claimCycle, SyncDiagnosticStage.CLAIM, SyncDiagnosticOutcome.FAILED)
            assertTrue(
                (
                    measuredEvent(
                        claimCycle,
                        SyncDiagnosticStage.PUSH,
                        SyncDiagnosticOutcome.FAILED,
                    ).durationNanos ?: -1L
                ) > 0L,
            )
            assertOneAggregatePushTerminal(claimCycle, SyncDiagnosticOutcome.FAILED)

            val transportCycle = cycleWithWork(monotonic = MutableMonotonicClock(stepPerCall = 10L))
            transportCycle.transport.pushException = IllegalStateException("transport failed")
            val result = engine(transportCycle).requestSync() as SyncCycleResult.Ran
            assertEquals(1, result.push?.retried)
            assertDuration(
                transportCycle,
                SyncDiagnosticStage.TRANSPORT,
                SyncDiagnosticOutcome.UNKNOWN,
            )
            assertEquals(
                1,
                transportCycle.storage.outbox
                    .getValue("P1")
                    .attempt,
            )
            assertOneAggregatePushTerminal(transportCycle, SyncDiagnosticOutcome.SUCCEEDED)
        }

    @Test
    fun cancelledTransportAndSettlementReportExactDurationsAndReleaseClaims() =
        runTest {
            val transportCycle = cycleWithWork(monotonic = MutableMonotonicClock(stepPerCall = 10L))
            val transportCancellation = CancellationException("cancelled transport")
            transportCycle.transport.pushException = transportCancellation
            val transportThrown =
                kotlin.test.assertFailsWith<CancellationException> {
                    engine(transportCycle).requestSync()
                }
            assertTrue(transportThrown === transportCancellation)
            assertDuration(
                transportCycle,
                SyncDiagnosticStage.TRANSPORT,
                SyncDiagnosticOutcome.CANCELLED,
            )
            assertOneAggregatePushTerminal(transportCycle, SyncDiagnosticOutcome.CANCELLED)
            assertTrue("P1" in transportCycle.storage.outbox)
            assertTrue(transportCycle.storage.releaseCalls.isNotEmpty())
            assertTrue(transportCycle.storage.claimed.isEmpty())

            val settleCycle = cycleWithWork(monotonic = MutableMonotonicClock(stepPerCall = 10L))
            val settleCancellation = CancellationException("cancelled settlement")
            settleCycle.storage.settleException = settleCancellation
            val settleThrown =
                kotlin.test.assertFailsWith<CancellationException> {
                    engine(settleCycle).requestSync()
                }
            assertTrue(settleThrown === settleCancellation)
            assertDuration(settleCycle, SyncDiagnosticStage.SETTLE, SyncDiagnosticOutcome.CANCELLED)
            assertOneAggregatePushTerminal(settleCycle, SyncDiagnosticOutcome.CANCELLED)
            assertTrue("P1" in settleCycle.storage.outbox)
            assertTrue(settleCycle.storage.releaseCalls.isNotEmpty())
            assertTrue(settleCycle.storage.claimed.isEmpty())
        }

    @Test
    fun cancellationAfterClaimCompletesReportsClaimDurationAndReleasesClaims() =
        runTest {
            val cycle = cycleWithWork(monotonic = MutableMonotonicClock(stepPerCall = 10L))
            val claimEntered = CompletableDeferred<Unit>()
            val finishClaim = CompletableDeferred<Unit>()
            val observedFailure = CompletableDeferred<Throwable>()
            cycle.storage.beforeClaim = {
                claimEntered.complete(Unit)
                finishClaim.await()
            }

            val worker =
                launch {
                    try {
                        engine(cycle).requestSync()
                    } catch (failure: Throwable) {
                        observedFailure.complete(failure)
                    }
                }
            claimEntered.await()
            val cancellation = CancellationException("cancelled during claim")
            worker.cancel(cancellation)
            finishClaim.complete(Unit)
            worker.join()

            assertTrue(observedFailure.isCompleted)
            assertTrue(observedFailure.await() === cancellation)
            assertDuration(cycle, SyncDiagnosticStage.CLAIM, SyncDiagnosticOutcome.CANCELLED)
            val claimEvents =
                cycle.diagnostics.events.filter {
                    it.stage ==
                        SyncDiagnosticStage.CLAIM
                }
            assertEquals(1, claimEvents.count { it.outcome == SyncDiagnosticOutcome.STARTED })
            assertEquals(1, claimEvents.count { it.outcome == SyncDiagnosticOutcome.CANCELLED })
            assertEquals(2, claimEvents.size)
            assertOneAggregatePushTerminal(cycle, SyncDiagnosticOutcome.CANCELLED)
            assertTrue("P1" in cycle.storage.outbox)
            assertTrue(cycle.storage.releaseCalls.isNotEmpty())
            assertTrue(cycle.storage.claimed.isEmpty())
        }

    @Test
    fun failedSettlementAndShelvingReportExactDurations() =
        runTest {
            val settleCycle = cycleWithWork(monotonic = MutableMonotonicClock(stepPerCall = 10L))
            settleCycle.storage.settleException = IllegalStateException("settlement failed")
            kotlin.test.assertFailsWith<IllegalStateException> { engine(settleCycle).requestSync() }
            assertDuration(settleCycle, SyncDiagnosticStage.SETTLE, SyncDiagnosticOutcome.FAILED)
            assertOneAggregatePushTerminal(settleCycle, SyncDiagnosticOutcome.FAILED)

            val shelveCycle = cycleWithWork(monotonic = MutableMonotonicClock(stepPerCall = 10L))
            shelveCycle.transport.pushResult =
                PushBatchResult(listOf(PushOutcome.TerminalRejected("P1", "rejected")))
            shelveCycle.storage.shelveException = IllegalStateException("shelving failed")
            kotlin.test.assertFailsWith<IllegalStateException> { engine(shelveCycle).requestSync() }
            assertDuration(
                shelveCycle,
                SyncDiagnosticStage.SETTLE,
                SyncDiagnosticOutcome.FAILED,
                "P1",
            )
            assertOneAggregatePushTerminal(shelveCycle, SyncDiagnosticOutcome.FAILED)
            assertTrue("P1" in shelveCycle.storage.outbox)
        }

    @Test
    fun cancelledShelvingReportsExactDurationAndPreservesTheOperation() =
        runTest {
            val cycle = cycleWithWork(monotonic = MutableMonotonicClock(stepPerCall = 10L))
            cycle.transport.pushResult =
                PushBatchResult(listOf(PushOutcome.TerminalRejected("P1", "rejected")))
            val cancellation = CancellationException("cancelled shelving")
            cycle.storage.shelveException = cancellation

            val thrown =
                kotlin.test.assertFailsWith<CancellationException> {
                    engine(cycle).requestSync()
                }

            assertTrue(thrown === cancellation)
            assertDuration(cycle, SyncDiagnosticStage.SETTLE, SyncDiagnosticOutcome.CANCELLED, "P1")
            assertOneAggregatePushTerminal(cycle, SyncDiagnosticOutcome.CANCELLED)
            assertTrue("P1" in cycle.storage.outbox)
        }

    @Test
    fun failedAndCancelledFetchReportExactDurationsAndOnePullTerminal() =
        runTest {
            val failedCycle = cycleWithWork(monotonic = MutableMonotonicClock(stepPerCall = 10L))
            failedCycle.transport.pullException = IllegalStateException("fetch failed")
            val failedResult = engine(failedCycle).requestSync() as SyncCycleResult.Ran
            assertEquals(PullStatus.FAILED, failedResult.pull?.status)
            assertDuration(failedCycle, SyncDiagnosticStage.FETCH, SyncDiagnosticOutcome.FAILED)
            assertTrue(
                (
                    measuredEvent(
                        failedCycle,
                        SyncDiagnosticStage.PULL,
                        SyncDiagnosticOutcome.FAILED,
                    ).durationNanos ?: -1L
                ) > 0L,
            )

            val cancelledCycle = cycleWithWork(monotonic = MutableMonotonicClock(stepPerCall = 10L))
            val cancellation = CancellationException("fetch cancelled")
            cancelledCycle.transport.pullException = cancellation
            val thrown =
                kotlin.test.assertFailsWith<CancellationException> {
                    engine(cancelledCycle).requestSync()
                }
            assertTrue(thrown === cancellation)
            assertDuration(
                cancelledCycle,
                SyncDiagnosticStage.FETCH,
                SyncDiagnosticOutcome.CANCELLED,
            )
            val pullTerminal =
                cancelledCycle.diagnostics.events.single {
                    it.stage == SyncDiagnosticStage.PULL &&
                        it.outcome == SyncDiagnosticOutcome.CANCELLED
                }
            assertTrue((pullTerminal.durationNanos ?: -1L) > 0L)
            assertEquals(
                1,
                cancelledCycle.diagnostics.events.count {
                    it.stage == SyncDiagnosticStage.PULL &&
                        it.outcome != SyncDiagnosticOutcome.STARTED
                },
            )
        }

    @Test
    fun applyCancellationAndShadowConfirmationFailureKeepPullOutcomesExact() =
        runTest {
            val cancelled = cycleWithWork(monotonic = MutableMonotonicClock(stepPerCall = 10L))
            val cancellation = CancellationException("apply cancelled")
            cancelled.applier.onApply = { throw cancellation }

            val thrown =
                kotlin.test.assertFailsWith<CancellationException> {
                    engine(cancelled).requestSync()
                }

            assertTrue(thrown === cancellation)
            assertDuration(
                cancelled,
                SyncDiagnosticStage.APPLY,
                SyncDiagnosticOutcome.CANCELLED,
                "e1",
            )
            assertTrue(
                (
                    measuredEvent(
                        cancelled,
                        SyncDiagnosticStage.PULL,
                        SyncDiagnosticOutcome.CANCELLED,
                    ).durationNanos ?: -1L
                ) > 0L,
            )
            assertEquals(null, cancelled.store.committed)

            val failed = cycleWithWork(monotonic = MutableMonotonicClock(stepPerCall = 10L))
            val primaryFailure = IllegalStateException("shadow confirmation failed")
            failed.storage.beforeConfirm = { throw primaryFailure }

            val applyFailure =
                kotlin.test.assertFailsWith<IllegalStateException> {
                    engine(failed).requestSync()
                }

            assertTrue(applyFailure === primaryFailure)
            assertDuration(failed, SyncDiagnosticStage.APPLY, SyncDiagnosticOutcome.FAILED, "e1")
            assertTrue(
                (
                    measuredEvent(failed, SyncDiagnosticStage.PULL, SyncDiagnosticOutcome.FAILED)
                        .durationNanos ?: -1L
                ) > 0L,
            )
            assertEquals(null, failed.store.committed)
        }

    @Test
    fun commitCancellationKeepsCursorUnadvancedAndReportsBothBoundaries() =
        runTest {
            val cycle = cycleWithWork(monotonic = MutableMonotonicClock(stepPerCall = 10L))
            val cancellation = CancellationException("commit cancelled")
            cycle.store.commitThrows = cancellation

            val thrown =
                kotlin.test.assertFailsWith<CancellationException> {
                    engine(cycle).requestSync()
                }

            assertTrue(thrown === cancellation)
            assertDuration(cycle, SyncDiagnosticStage.COMMIT, SyncDiagnosticOutcome.CANCELLED)
            assertTrue(
                (
                    measuredEvent(cycle, SyncDiagnosticStage.PULL, SyncDiagnosticOutcome.CANCELLED)
                        .durationNanos ?: -1L
                ) > 0L,
            )
            assertEquals(null, cycle.store.committed)
            assertEquals(1, cycle.store.commitCount)
        }

    @Test
    fun invalidPageFailedCommitPageLimitAndScopeLossHaveMeasuredPullTerminals() =
        runTest {
            val invalid = cycleWithWork(monotonic = MutableMonotonicClock(stepPerCall = 10L))
            invalid.transport.pullPages.clear()
            invalid.transport.pullPages.add(PullPage(emptyList(), null, hasMore = true))
            val invalidResult = engine(invalid).requestSync() as SyncCycleResult.Ran
            assertEquals(PullStatus.HELD, invalidResult.pull?.status)
            assertDuration(invalid, SyncDiagnosticStage.VALIDATE, SyncDiagnosticOutcome.FAILED)
            assertTrue(
                (
                    measuredEvent(invalid, SyncDiagnosticStage.PULL, SyncDiagnosticOutcome.HELD)
                        .durationNanos ?: -1L
                ) > 0L,
            )

            val commit = cycleWithWork(monotonic = MutableMonotonicClock(stepPerCall = 10L))
            commit.store.commitThrows = IllegalStateException("commit failed")
            val commitResult = engine(commit).requestSync() as SyncCycleResult.Ran
            assertEquals(PullStatus.HELD, commitResult.pull?.status)
            assertDuration(commit, SyncDiagnosticStage.COMMIT, SyncDiagnosticOutcome.FAILED)
            assertTrue(
                (
                    measuredEvent(commit, SyncDiagnosticStage.PULL, SyncDiagnosticOutcome.HELD)
                        .durationNanos ?: -1L
                ) > 0L,
            )

            val pageLimit = cycleWithWork(monotonic = MutableMonotonicClock(stepPerCall = 10L))
            pageLimit.transport.pullPages.clear()
            pageLimit.transport.pullPages.add(
                PullPage(emptyList(), SyncCursor("c1"), hasMore = true),
            )
            val pageLimitResult =
                engine(
                    pageLimit,
                    maxPullPages = 1,
                ).requestSync() as SyncCycleResult.Ran
            assertEquals(PullStatus.HELD, pageLimitResult.pull?.status)
            assertTrue(
                (
                    measuredEvent(pageLimit, SyncDiagnosticStage.PULL, SyncDiagnosticOutcome.HELD)
                        .durationNanos ?: -1L
                ) > 0L,
            )

            val scopeLoss = cycleWithWork(monotonic = MutableMonotonicClock(stepPerCall = 10L))
            scopeLoss.transport.onPull =
                { _, _ -> scopeLoss.store.liveLease = TestLease("new-incarnation") }
            val scopeLossResult = engine(scopeLoss).requestSync() as SyncCycleResult.Ran
            assertEquals(PullStatus.SCOPE_GONE, scopeLossResult.pull?.status)
            val scopeTerminal =
                measuredEvent(scopeLoss, SyncDiagnosticStage.PULL, SyncDiagnosticOutcome.FAILED)
            assertEquals("scope-gone", scopeTerminal.reasonCode)
            assertTrue((scopeTerminal.durationNanos ?: -1L) > 0L)

            val lostBeforeCommit =
                cycleWithWork(monotonic = MutableMonotonicClock(stepPerCall = 10L))
            lostBeforeCommit.applier.onApply = {
                lostBeforeCommit.store.liveLease = TestLease("new-incarnation")
            }
            val lostResult = engine(lostBeforeCommit).requestSync() as SyncCycleResult.Ran
            assertEquals(PullStatus.SCOPE_GONE, lostResult.pull?.status)
            assertEquals(null, lostBeforeCommit.store.committed)
            assertEquals(
                SyncDiagnosticReasons.SCOPE_GONE,
                measuredEvent(
                    lostBeforeCommit,
                    SyncDiagnosticStage.SCOPE,
                    SyncDiagnosticOutcome.FAILED,
                ).reasonCode,
            )
            assertEquals(
                SyncDiagnosticReasons.SCOPE_GONE,
                measuredEvent(
                    lostBeforeCommit,
                    SyncDiagnosticStage.PULL,
                    SyncDiagnosticOutcome.FAILED,
                ).reasonCode,
            )
        }

    @Test
    fun missingMonotonicClockLeavesEveryDurationNull() =
        runTest {
            val cycle = cycleWithWork()

            engine(cycle, useMonotonicClock = false).requestSync()

            assertTrue(cycle.diagnostics.events.isNotEmpty())
            assertTrue(cycle.diagnostics.events.all { it.durationNanos == null })
        }

    @Test
    fun cycleResultKeepsItsDurationWhenNoDiagnosticsObserverIsConfigured() =
        runTest {
            val cycle = cycleWithWork(monotonic = MutableMonotonicClock(stepPerCall = 10L))

            val result = engine(cycle, diagnostics = null).requestSync() as SyncCycleResult.Ran

            assertTrue((result.durationNanos ?: -1L) > 0L)
        }

    @Test
    fun observerTimeIsExcludedFromTheTransportDuration() =
        runTest {
            val cycle = cycleWithWork(monotonic = MutableMonotonicClock(stepPerCall = 10L))
            val events = mutableListOf<SyncDiagnosticEvent>()
            val slowObserver =
                object : SyncDiagnostics {
                    override fun record(event: SyncDiagnosticEvent) {
                        events += event
                        repeat(100) { cycle.monotonic.nowNanos() }
                    }
                }

            engine(cycle, diagnostics = slowObserver).requestSync()

            val transport =
                events.single {
                    it.stage == SyncDiagnosticStage.TRANSPORT &&
                        it.outcome == SyncDiagnosticOutcome.SUCCEEDED
                }
            assertEquals(10L, transport.durationNanos)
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
