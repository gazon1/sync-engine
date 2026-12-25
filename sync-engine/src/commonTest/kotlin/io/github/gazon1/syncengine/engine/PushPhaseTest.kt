package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.DeadLetterKind
import io.github.gazon1.syncengine.contract.PushBatchResult
import io.github.gazon1.syncengine.contract.PushOutcome
import io.github.gazon1.syncengine.contract.SyncDiagnosticEvent
import io.github.gazon1.syncengine.contract.SyncDiagnostics
import io.github.gazon1.syncengine.contract.SyncScopeLease
import io.github.gazon1.syncengine.contract.SyncValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PushPhaseTest {
    private fun phase(
        storage: InMemoryStorage,
        transport: InMemoryTransport,
        cursorStore: InMemoryCursorStore = InMemoryCursorStore(liveLease = TestLease("inc-1")),
        maxAttempts: Int = 5,
        clock: MutableWallClock = MutableWallClock(),
        diagnostics: SyncDiagnostics? = null,
    ) = PushPhase(
        transport,
        storage,
        cursorStore,
        clock,
        diagnostics = diagnostics,
        maxAttempts = maxAttempts,
    )

    private fun seedPending(
        storage: InMemoryStorage,
        patchId: String,
        scope: io.github.gazon1.syncengine.contract.SyncScope = testScope,
        docId: String = "doc-1",
        attempt: Int = 0,
        inFlight: String? = patchId,
    ) {
        storage.seedOutbox(
            outboxRecord(patchId, scope = scope, documentId = docId, attempt = attempt),
        )
        storage.seedShadow(
            shadowRecord(
                scope = scope,
                documentId = docId,
                inFlightPatchId = inFlight,
            ),
        )
    }

    @Test
    fun partialBatchOutcomesSettleIndependentlyAndPreservePatchIds() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1")
            seedPending(storage, "P2", docId = "doc-2")
            seedPending(storage, "P3", docId = "doc-3")

            transport.pushResult =
                PushBatchResult(
                    listOf(
                        PushOutcome.Accepted("P1", 10L),
                        PushOutcome.RetryableFailure("P2", "busy"),
                        PushOutcome.DeliveryUnknown("P3", "timeout"),
                    ),
                )

            val summary = phase(storage, transport).run(testScope)

            assertEquals(3, summary.processed)
            assertEquals(1, summary.accepted)
            assertEquals(2, summary.retried)
            assertEquals(0, summary.deadLettered)

            assertEquals(1, storage.settleCalls.size)
            val settled = storage.settleCalls.single().outcomes
            assertEquals(
                listOf("P1", "P2", "P3"),
                settled.map { it.patchId },
            )
            val expectedMarkers = mapOf("P1" to "P1", "P2" to "P2", "P3" to "P3")
            assertEquals(expectedMarkers, storage.settleCalls.single().expectedMarkers)

            // Accepted patch removed; retryable/unknown preserved with incremented attempts.
            assertTrue("P1" !in storage.outbox)
            assertTrue("P2" in storage.outbox)
            assertTrue("P3" in storage.outbox)
            assertEquals(1, storage.outbox["P2"]!!.attempt)
            assertEquals(1, storage.outbox["P3"]!!.attempt)
            assertTrue(storage.deadLetters.isEmpty())

            // Claims are released as a safety net for the whole batch.
            assertTrue(storage.releaseCalls.any { it.second.containsAll(listOf("P1", "P2", "P3")) })
        }

    @Test
    fun deliveryUnknownFromTransportExceptionPreservesIdAndIsNotSuccessOrRejection() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1")
            transport.pushException = RuntimeException("timeout after send")

            val summary = phase(storage, transport).run(testScope)

            assertEquals(1, summary.processed)
            assertEquals(0, summary.accepted)
            assertEquals(1, summary.retried)
            assertEquals(0, summary.deadLettered)

            assertEquals(
                listOf(listOf("P1")),
                transport.pushCalls.map { it.map { p -> p.patch.patchId } },
            )
            val outcome =
                storage.settleCalls
                    .single()
                    .outcomes
                    .single()
            assertTrue(outcome is PushOutcome.DeliveryUnknown)
            assertEquals("P1", outcome.patchId)
            assertTrue("P1" in storage.outbox)
            assertEquals(1, storage.outbox["P1"]!!.attempt)
            assertTrue(storage.deadLetters.isEmpty())
        }

    @Test
    fun retryBudgetExhaustionDeadLettersAsReturnableRetryKind() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P4", attempt = 2)
            transport.pushResult =
                PushBatchResult(
                    listOf(PushOutcome.RetryableFailure("P4", "busy")),
                )

            val summary = phase(storage, transport, maxAttempts = 3).run(testScope)

            assertEquals(1, summary.deadLettered)
            assertTrue(storage.settleCalls.isEmpty())
            val dead = storage.deadLetters.single()
            assertEquals("P4", dead.operationId)
            assertEquals(DeadLetterKind.RETRY_BUDGET_EXHAUSTED, dead.kind)
            assertEquals("Task", dead.documentType)
            assertEquals("doc-1", dead.documentId)
            assertEquals(3, dead.attempts)
            assertTrue("P4" !in storage.outbox)
        }

    @Test
    fun terminalRejectionDeadLettersAsNonReturnableKind() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P5")
            transport.pushResult =
                PushBatchResult(
                    listOf(PushOutcome.TerminalRejected("P5", "too_old")),
                )

            val summary = phase(storage, transport).run(testScope)

            assertEquals(1, summary.deadLettered)
            assertTrue(storage.settleCalls.isEmpty())
            val dead = storage.deadLetters.single()
            assertEquals("P5", dead.operationId)
            assertEquals(DeadLetterKind.TERMINAL_OUTBOUND_REJECTION, dead.kind)
            assertEquals("too_old", dead.reasonCode)
            assertEquals("Task", dead.documentType)
            assertEquals("doc-1", dead.documentId)
            assertEquals(1, dead.attempts)
            assertTrue("P5" !in storage.outbox)
        }

    @Test
    fun transportReceivesEachPatchWithItsOriginatingScope() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            storage.seedOutbox(
                outboxRecord("P-account", scope = accountScope, documentId = "doc-account"),
            )
            storage.seedShadow(
                shadowRecord(
                    scope = accountScope,
                    documentId = "doc-account",
                    inFlightPatchId = "P-account",
                ),
            )
            transport.pushHandler = {
                PushBatchResult(listOf(PushOutcome.Accepted("P-account", 1L)))
            }

            phase(storage, transport).run(accountScope)

            val sent = transport.pushCalls.single().single()
            assertEquals("P-account", sent.patch.patchId)
            assertEquals(accountScope, sent.scope)
            assertEquals("", sent.scope.profileId)
            assertEquals(accountScope, transport.pushScopes.single())
        }

    @Test
    fun acceptedOutcomePromotesInFlightFieldsToConfirmedShadow() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            storage.seedOutbox(outboxRecord("P1", documentId = "doc-1"))
            storage.seedShadow(
                shadowRecord(
                    documentId = "doc-1",
                    inFlightPatchId = "P1",
                    confirmedFields = mapOf("title" to SyncValue.Text("confirmed")),
                    inFlightFields =
                        mapOf(
                            "title" to SyncValue.Text("pending"),
                            "done" to SyncValue.BooleanValue(true),
                        ),
                ),
            )
            transport.pushResult = PushBatchResult(listOf(PushOutcome.Accepted("P1", 7L)))

            phase(storage, transport).run(testScope)

            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals(
                mapOf(
                    "title" to SyncValue.Text("pending"),
                    "done" to SyncValue.BooleanValue(true),
                ),
                shadow.confirmedFields,
            )
            assertEquals(7L, shadow.confirmedVersion)
            assertEquals(null, shadow.inFlightPatchId)
            assertEquals(null, shadow.inFlightFields)
        }

    @Test
    fun staleInFlightResponseCannotConfirmNewerShadow() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            storage.seedOutbox(outboxRecord("P1", documentId = "doc-1"))
            storage.seedShadow(
                shadowRecord(
                    documentId = "doc-1",
                    inFlightPatchId = "P1",
                    confirmedFields = mapOf("title" to SyncValue.Text("confirmed")),
                    inFlightFields = mapOf("title" to SyncValue.Text("old-pending")),
                ),
            )

            transport.pushHandler = {
                // A newer local mutation P2 supersedes P1 while the request is in flight.
                val key = storage.shadowKey(testScope, "Task", "doc-1")
                val current = storage.shadows[key]!!
                storage.shadows[key] =
                    current.copy(
                        inFlightPatchId = "P2",
                        inFlightFields = mapOf("title" to SyncValue.Text("new-pending")),
                    )
                PushBatchResult(listOf(PushOutcome.Accepted("P1", 99L)))
            }

            phase(storage, transport).run(testScope)

            // The stale P1 settlement was guarded and did not touch the shadow.
            assertTrue("P1" in storage.guardedSkips)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals("P2", shadow.inFlightPatchId)
            assertEquals(mapOf("title" to SyncValue.Text("new-pending")), shadow.inFlightFields)
            assertEquals(mapOf("title" to SyncValue.Text("confirmed")), shadow.confirmedFields)
            assertEquals(1L, shadow.confirmedVersion)
        }

    @Test
    fun sameDocumentIdInDifferentScopesIsIsolated() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", scope = testScope, docId = "shared-doc")
            seedPending(storage, "PX", scope = otherScope, docId = "shared-doc")

            transport.pushResult = PushBatchResult(listOf(PushOutcome.Accepted("P1", 1L)))

            phase(storage, transport).run(testScope)

            // Only the active scope's patch was claimed and sent.
            assertEquals(
                listOf(listOf("P1")),
                transport.pushCalls.map {
                    it.map { p ->
                        p.patch.patchId
                    }
                },
            )
            // Other scope's outbox and shadow are untouched.
            assertTrue("PX" in storage.outbox)
            val otherShadow = storage.shadows[storage.shadowKey(otherScope, "Task", "shared-doc")]
            assertEquals("PX", otherShadow!!.inFlightPatchId)
            assertTrue(storage.releaseCalls.all { it.first == testScope })
        }

    @Test
    fun cancellationReleasesClaimsWithoutLosingOutboxWork() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1")
            seedPending(storage, "P2", docId = "doc-2")
            transport.pushGate = CompletableDeferred()

            val job = launch { phase(storage, transport).run(testScope) }
            runCurrent()
            // Push is suspended at the gate with P1/P2 claimed.
            assertTrue("P1" in storage.claimed)
            assertTrue("P2" in storage.claimed)

            job.cancel()
            job.join()

            // Claims released, outbox rows preserved for a later retry.
            assertTrue(storage.releaseCalls.any { it.second.containsAll(listOf("P1", "P2")) })
            assertTrue("P1" in storage.outbox)
            assertTrue("P2" in storage.outbox)
        }

    @Test
    fun unknownPatchIdInvalidatesWholeResponseAsDeliveryUnknown() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1")
            seedPending(storage, "P2", docId = "doc-2")
            transport.pushResult =
                PushBatchResult(
                    listOf(
                        PushOutcome.Accepted("P1", 10L),
                        PushOutcome.Accepted("UNKNOWN", 20L),
                    ),
                )

            val summary = phase(storage, transport).run(testScope)

            assertEquals(2, summary.processed)
            assertEquals(0, summary.accepted)
            assertEquals(2, summary.retried)
            assertEquals(0, summary.deadLettered)

            val settle = storage.settleCalls.single()
            assertEquals(listOf("P1", "P2"), settle.outcomes.map { it.patchId })
            assertTrue(settle.outcomes.all { it is PushOutcome.DeliveryUnknown })
            assertEquals(mapOf("P1" to "P1", "P2" to "P2"), settle.expectedMarkers)

            assertTrue("P1" in storage.outbox)
            assertTrue("P2" in storage.outbox)
            assertEquals(1, storage.outbox["P1"]!!.attempt)
            assertEquals(1, storage.outbox["P2"]!!.attempt)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals("P1", shadow.inFlightPatchId)
            assertEquals(1L, shadow.confirmedVersion)
            assertTrue(storage.deadLetters.isEmpty())
        }

    @Test
    fun unknownPatchIdPreventsTerminalRejectionDeadLetter() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1")
            seedPending(storage, "P2", docId = "doc-2")
            transport.pushResult =
                PushBatchResult(
                    listOf(
                        PushOutcome.TerminalRejected("P1", "too_old"),
                        PushOutcome.Accepted("UNKNOWN", 20L),
                    ),
                )

            val summary = phase(storage, transport).run(testScope)

            assertEquals(2, summary.processed)
            assertEquals(0, summary.accepted)
            assertEquals(2, summary.retried)
            assertEquals(0, summary.deadLettered)
            val settle = storage.settleCalls.single()
            assertEquals(listOf("P1", "P2"), settle.outcomes.map { it.patchId })
            assertTrue(settle.outcomes.all { it is PushOutcome.DeliveryUnknown })
            assertTrue("P1" in storage.outbox)
            assertTrue("P2" in storage.outbox)
            assertEquals(1, storage.outbox["P1"]!!.attempt)
            assertEquals(1, storage.outbox["P2"]!!.attempt)
            assertTrue(storage.deadLetters.isEmpty())
        }

    @Test
    fun unknownPatchIdResponseStillHonorsRetryBudget() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", attempt = 2)
            transport.pushResult =
                PushBatchResult(
                    listOf(
                        PushOutcome.Accepted("P1", 10L),
                        PushOutcome.Accepted("UNKNOWN", 20L),
                    ),
                )

            val summary = phase(storage, transport, maxAttempts = 3).run(testScope)

            assertEquals(0, summary.accepted)
            assertEquals(1, summary.deadLettered)
            assertTrue(storage.settleCalls.isEmpty())
            val dead = storage.deadLetters.single()
            assertEquals("P1", dead.operationId)
            assertEquals(DeadLetterKind.RETRY_BUDGET_EXHAUSTED, dead.kind)
            assertTrue("P1" !in storage.outbox)
        }

    @Test
    fun incompleteResponseInvalidatesWholeBatchAsDeliveryUnknown() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1")
            seedPending(storage, "P2", docId = "doc-2")
            transport.pushResult = PushBatchResult(listOf(PushOutcome.Accepted("P1", 5L)))

            val summary = phase(storage, transport).run(testScope)

            assertEquals(2, summary.processed)
            assertEquals(0, summary.accepted)
            assertEquals(2, summary.retried)
            assertEquals(0, summary.deadLettered)

            val settle = storage.settleCalls.single()
            assertEquals(listOf("P1", "P2"), settle.outcomes.map { it.patchId })
            assertTrue(settle.outcomes.all { it is PushOutcome.DeliveryUnknown })
            assertEquals(mapOf("P1" to "P1", "P2" to "P2"), settle.expectedMarkers)

            assertTrue("P1" in storage.outbox)
            assertTrue("P2" in storage.outbox)
            assertEquals(1, storage.outbox["P1"]!!.attempt)
            assertEquals(1, storage.outbox["P2"]!!.attempt)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals("P1", shadow.inFlightPatchId)
            assertEquals(1L, shadow.confirmedVersion)
            assertTrue(storage.deadLetters.isEmpty())
        }

    @Test
    fun incompleteResponseHonorsRetryBudgetForEverySentPatch() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1", attempt = 2)
            seedPending(storage, "P2", docId = "doc-2", attempt = 2)
            transport.pushResult = PushBatchResult(listOf(PushOutcome.Accepted("P1", 5L)))

            val summary = phase(storage, transport, maxAttempts = 3).run(testScope)

            assertEquals(2, summary.processed)
            assertEquals(0, summary.accepted)
            assertEquals(0, summary.retried)
            assertEquals(2, summary.deadLettered)
            assertTrue(storage.settleCalls.isEmpty())
            assertEquals(listOf("P1", "P2"), storage.deadLetters.map { it.operationId })
            assertTrue(
                storage.deadLetters.all {
                    it.kind == DeadLetterKind.RETRY_BUDGET_EXHAUSTED
                },
            )
            assertTrue("P1" !in storage.outbox)
            assertTrue("P2" !in storage.outbox)
        }

    @Test
    fun fullResponseKeepsPerPatchOutcomesIndependent() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1")
            seedPending(storage, "P2", docId = "doc-2")
            transport.pushResult =
                PushBatchResult(
                    listOf(
                        PushOutcome.Accepted("P1", 10L),
                        PushOutcome.RetryableFailure("P2", "busy"),
                    ),
                )

            val summary = phase(storage, transport).run(testScope)

            assertEquals(2, summary.processed)
            assertEquals(1, summary.accepted)
            assertEquals(1, summary.retried)
            assertEquals(0, summary.deadLettered)
            val settled =
                storage.settleCalls
                    .single()
                    .outcomes
                    .associateBy { it.patchId }
            assertEquals(PushOutcome.Accepted("P1", 10L), settled.getValue("P1"))
            assertEquals(PushOutcome.RetryableFailure("P2", "busy"), settled.getValue("P2"))
            assertTrue("P1" !in storage.outbox)
            assertTrue("P2" in storage.outbox)
            assertEquals(1, storage.outbox["P2"]!!.attempt)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals(null, shadow.inFlightPatchId)
            assertEquals(10L, shadow.confirmedVersion)
        }

    @Test
    fun invalidPushResultConstructionFailurePreservesDeliveryUnknownForWholeBatch() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1")
            seedPending(storage, "P2", docId = "doc-2")
            transport.pushHandler = {
                throw IllegalArgumentException(
                    "push batch outcomes must not contain duplicate patch IDs: [P1, P1]",
                )
            }

            val summary = phase(storage, transport).run(testScope)

            assertEquals(2, summary.processed)
            assertEquals(0, summary.accepted)
            assertEquals(2, summary.retried)
            assertEquals(0, summary.deadLettered)
            val settle = storage.settleCalls.single()
            assertEquals(listOf("P1", "P2"), settle.outcomes.map { it.patchId })
            assertTrue(settle.outcomes.all { it is PushOutcome.DeliveryUnknown })
            assertTrue("P1" in storage.outbox)
            assertTrue("P2" in storage.outbox)
            assertEquals(1, storage.outbox["P1"]!!.attempt)
            assertEquals(1, storage.outbox["P2"]!!.attempt)
            assertTrue(storage.deadLetters.isEmpty())
        }

    @Test
    fun cleanupFailureAfterSuccessfulPushPropagatesAndPreservesSettlement() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1")
            transport.pushResult = PushBatchResult(listOf(PushOutcome.Accepted("P1", 10L)))
            val releaseFailure = IllegalStateException("release failed")
            storage.releaseException = releaseFailure

            val thrown =
                assertFailsWith<IllegalStateException> {
                    phase(storage, transport).run(testScope)
                }

            assertTrue(thrown === releaseFailure)
            val settle = storage.settleCalls.single()
            assertEquals(listOf("P1"), settle.outcomes.map { it.patchId })
            assertTrue("P1" in storage.releaseCalls.single().second)
            assertTrue("P1" !in storage.outbox)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals(null, shadow.inFlightPatchId)
            assertEquals(10L, shadow.confirmedVersion)
            assertTrue(storage.deadLetters.isEmpty())
        }

    @Test
    fun cleanupFailureAfterPrimaryFailureIsSuppressedAndDoesNotReplacePrimaryCause() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1")
            transport.pushResult = PushBatchResult(listOf(PushOutcome.Accepted("P1", 10L)))
            val primaryFailure = IllegalStateException("settlement failed")
            val releaseFailure = IllegalStateException("release failed")
            storage.settleException = primaryFailure
            storage.releaseException = releaseFailure

            val thrown =
                assertFailsWith<IllegalStateException> {
                    phase(storage, transport).run(testScope)
                }

            assertTrue(thrown === primaryFailure)
            assertEquals(listOf(releaseFailure), thrown.suppressedExceptions)
            assertTrue(storage.releaseCalls.any { "P1" in it.second })
            assertTrue("P1" in storage.outbox)
        }

    @Test
    fun cleanupFailureDuringCancellationPreservesCancellationAndSuppressedCause() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1")
            transport.pushGate = CompletableDeferred()
            val releaseFailure = IllegalStateException("release failed")
            storage.releaseException = releaseFailure
            val observed = CompletableDeferred<Throwable>()

            val job =
                launch {
                    try {
                        phase(storage, transport).run(testScope)
                    } catch (error: Throwable) {
                        observed.complete(error)
                    }
                }
            runCurrent()
            assertTrue("P1" in storage.claimed)

            job.cancel()
            job.join()

            val error = observed.await()
            assertTrue(error is CancellationException)
            assertEquals(listOf(releaseFailure), error.suppressedExceptions)
            assertTrue(storage.releaseCalls.any { "P1" in it.second })
            assertTrue("P1" in storage.outbox)
        }

    @Test
    fun diagnosticsFailureDoesNotChangeSuccessfulPushResult() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1")
            transport.pushResult = PushBatchResult(listOf(PushOutcome.Accepted("P1", 10L)))
            var recordCalls = 0
            val diagnostics =
                object : SyncDiagnostics {
                    override fun record(event: SyncDiagnosticEvent) {
                        recordCalls++
                        throw IllegalStateException("diagnostics failed")
                    }
                }

            val summary = phase(storage, transport, diagnostics = diagnostics).run(testScope)

            assertEquals(1, summary.processed)
            assertEquals(1, summary.accepted)
            assertEquals(0, summary.retried)
            assertEquals(0, summary.deadLettered)
            assertEquals(1, recordCalls)
            assertEquals(1, transport.pushCalls.size)
            assertEquals(1, storage.settleCalls.size)
            assertTrue("P1" !in storage.outbox)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals(null, shadow.inFlightPatchId)
            assertEquals(10L, shadow.confirmedVersion)
            assertTrue(storage.releaseCalls.isNotEmpty())
        }

    @Test
    fun diagnosticsFailureDoesNotMaskPushFailure() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1")
            transport.pushResult = PushBatchResult(listOf(PushOutcome.Accepted("P1", 10L)))
            val primaryFailure = IllegalStateException("settlement failed")
            storage.settleException = primaryFailure
            val diagnostics =
                object : SyncDiagnostics {
                    override fun record(event: SyncDiagnosticEvent): Unit =
                        throw IllegalStateException("diagnostics failed")
                }

            val thrown =
                assertFailsWith<IllegalStateException> {
                    phase(storage, transport, diagnostics = diagnostics).run(testScope)
                }

            assertTrue(thrown === primaryFailure)
            assertTrue("P1" in storage.outbox)
            assertTrue(storage.releaseCalls.isNotEmpty())
        }

    @Test
    fun constructorRejectsNonPositiveAttemptsAndBatchLimit() {
        for (invalid in listOf(0, -1)) {
            assertFailsWith<IllegalArgumentException> {
                PushPhase(
                    InMemoryTransport(),
                    InMemoryStorage(),
                    InMemoryCursorStore(liveLease = TestLease("inc-1")),
                    MutableWallClock(),
                    maxAttempts = invalid,
                )
            }
            assertFailsWith<IllegalArgumentException> {
                PushPhase(
                    InMemoryTransport(),
                    InMemoryStorage(),
                    InMemoryCursorStore(liveLease = TestLease("inc-1")),
                    MutableWallClock(),
                    batchLimit = invalid,
                )
            }
        }
    }

    @Test
    fun positiveAttemptsAndBatchLimitRemainAccepted() =
        runTest {
            val summary =
                PushPhase(
                    InMemoryTransport(),
                    InMemoryStorage(),
                    InMemoryCursorStore(liveLease = TestLease("inc-1")),
                    MutableWallClock(),
                    maxAttempts = 1,
                    batchLimit = 1,
                ).run(testScope)

            assertEquals(0, summary.processed)
        }

    @Test
    fun staleLeaseDuringPushRejectsSettlementAndPreservesOutbox() =
        runTest {
            val lease1 = TestLease("inc-1")
            val lease2 = TestLease("inc-2")
            val storage = InMemoryStorage()
            storage.liveLease = lease1
            seedPending(storage, "P1", docId = "doc-1")
            val store = InMemoryCursorStore(liveLease = lease1)
            val transport = InMemoryTransport()
            val gate = CompletableDeferred<Unit>()
            transport.pushGate = gate
            transport.liveLease = lease1
            transport.pushHandler = {
                PushBatchResult(listOf(PushOutcome.Accepted("P1", 10L)))
            }
            val pushPhase = phase(storage, transport, cursorStore = store)

            val first = async { pushPhase.run(testScope) }
            runCurrent()
            assertTrue("P1" in storage.claimed)

            store.liveLease = lease2
            storage.liveLease = lease2
            storage.claimed.clear()
            storage.claimed.add("P1")
            gate.complete(Unit)
            val staleSummary = first.await()

            assertEquals(1, staleSummary.processed)
            assertEquals(0, staleSummary.accepted)
            assertEquals(0, staleSummary.retried)
            assertEquals(0, staleSummary.deadLettered)
            assertEquals<List<SyncScopeLease>>(listOf(lease1), transport.pushLeases)
            assertTrue(storage.settleCalls.isEmpty())
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals("P1", shadow.inFlightPatchId)
            assertEquals(1L, shadow.confirmedVersion)
            assertTrue("P1" in storage.outbox)
            assertTrue("P1" in storage.claimed)
            assertTrue(storage.releaseCalls.any { "P1" in it.second })
            assertEquals(1, storage.staleReleaseRejections)
            assertTrue(storage.deadLetters.isEmpty())

            transport.pushGate = null
            transport.liveLease = lease2
            val secondStore = InMemoryCursorStore(liveLease = lease2)
            val second = phase(storage, transport, cursorStore = secondStore).run(testScope)

            assertEquals(1, second.processed)
            assertEquals(1, second.accepted)
            assertTrue("P1" !in storage.outbox)
            val updatedShadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals(null, updatedShadow.inFlightPatchId)
            assertEquals(10L, updatedShadow.confirmedVersion)
        }

    @Test
    fun staleLeaseBeforeTransportSendSkipsPushAndPreservesNewIncarnationClaims() =
        runTest {
            val lease1 = TestLease("inc-1")
            val lease2 = TestLease("inc-2")
            val storage = InMemoryStorage()
            storage.liveLease = lease1
            seedPending(storage, "P1", docId = "doc-1")
            val store = InMemoryCursorStore(liveLease = lease1)
            storage.onClaim = {
                store.liveLease = lease2
                storage.liveLease = lease2
                storage.claimed.clear()
                storage.claimed.add("P1")
            }
            val transport = InMemoryTransport()

            val summary = phase(storage, transport, cursorStore = store).run(testScope)

            assertEquals(1, summary.processed)
            assertEquals(0, summary.accepted)
            assertTrue(transport.pushCalls.isEmpty())
            assertTrue(storage.settleCalls.isEmpty())
            assertTrue(storage.releaseCalls.any { "P1" in it.second })
            assertEquals(1, storage.staleReleaseRejections)
            assertTrue("P1" in storage.outbox)
            assertTrue("P1" in storage.claimed)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals("P1", shadow.inFlightPatchId)
            assertEquals(1L, shadow.confirmedVersion)
        }

    @Test
    fun leaseCheckFailurePropagatesAndReleasesClaims() =
        runTest {
            val lease1 = TestLease("inc-1")
            val storage = InMemoryStorage()
            storage.liveLease = lease1
            seedPending(storage, "P1", docId = "doc-1")
            val store = InMemoryCursorStore(liveLease = lease1)
            val leaseFailure = IllegalStateException("lease check failed")
            storage.onClaim = {
                store.onCapture = {
                    throw leaseFailure
                }
            }
            val transport = InMemoryTransport()

            val thrown =
                assertFailsWith<IllegalStateException> {
                    phase(storage, transport, cursorStore = store).run(testScope)
                }

            assertTrue(thrown === leaseFailure)
            assertTrue(storage.releaseCalls.any { "P1" in it.second })
            assertTrue("P1" in storage.outbox)
            assertTrue("P1" !in storage.claimed)
            assertTrue(transport.pushCalls.isEmpty())
            assertTrue(storage.settleCalls.isEmpty())
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals("P1", shadow.inFlightPatchId)
            assertEquals(1L, shadow.confirmedVersion)
        }

    @Test
    fun cancellationWithStaleLeasePreservesNewIncarnationClaimsAndCancellation() =
        runTest {
            val lease1 = TestLease("inc-1")
            val lease2 = TestLease("inc-2")
            val storage = InMemoryStorage()
            storage.liveLease = lease1
            seedPending(storage, "P1", docId = "doc-1")
            val store = InMemoryCursorStore(liveLease = lease1)
            val transport = InMemoryTransport()
            val gate = CompletableDeferred<Unit>()
            transport.pushGate = gate
            transport.liveLease = lease1
            val observed = CompletableDeferred<Throwable>()

            val job =
                launch {
                    try {
                        phase(storage, transport, cursorStore = store).run(testScope)
                    } catch (error: Throwable) {
                        observed.complete(error)
                    }
                }
            runCurrent()
            assertTrue("P1" in storage.claimed)

            store.liveLease = lease2
            storage.liveLease = lease2
            storage.claimed.clear()
            storage.claimed.add("P1")
            job.cancel()
            job.join()

            val error = observed.await()
            assertTrue(error is CancellationException)
            assertTrue(storage.releaseCalls.any { "P1" in it.second })
            assertEquals(1, storage.staleReleaseRejections)
            assertTrue("P1" in storage.outbox)
            assertTrue("P1" in storage.claimed)
            assertTrue(storage.settleCalls.isEmpty())
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals("P1", shadow.inFlightPatchId)
            assertEquals(1L, shadow.confirmedVersion)
        }

    @Test
    fun storageBoundaryRejectsSettlementWhenLeaseChangesAfterPrecheck() =
        runTest {
            val lease1 = TestLease("inc-1")
            val lease2 = TestLease("inc-2")
            val storage = InMemoryStorage()
            storage.liveLease = lease1
            seedPending(storage, "P1", docId = "doc-1")
            val store = InMemoryCursorStore(liveLease = lease1)
            val transport = InMemoryTransport()
            transport.pushResult = PushBatchResult(listOf(PushOutcome.Accepted("P1", 10L)))
            storage.beforeSettle = {
                store.liveLease = lease2
                storage.liveLease = lease2
                storage.claimed.clear()
                storage.claimed.add("P1")
            }

            val summary = phase(storage, transport, cursorStore = store).run(testScope)

            assertEquals(1, summary.processed)
            assertEquals(0, summary.accepted)
            val settle = storage.settleCalls.single()
            assertEquals(lease1, settle.lease)
            assertEquals(1, storage.staleSettleRejections)
            assertTrue("P1" in storage.outbox)
            assertTrue("P1" in storage.claimed)
            assertTrue(storage.releaseCalls.any { "P1" in it.second })
            assertEquals(1, storage.staleReleaseRejections)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals("P1", shadow.inFlightPatchId)
            assertEquals(1L, shadow.confirmedVersion)
            assertTrue(storage.deadLetters.isEmpty())
        }

    @Test
    fun claimOutboxRejectsStaleLeaseAtStorageBoundaryAndLeavesNewIncarnationWork() =
        runTest {
            val lease1 = TestLease("inc-1")
            val lease2 = TestLease("inc-2")
            val storage = InMemoryStorage()
            storage.liveLease = lease1
            seedPending(storage, "P1", docId = "doc-1")
            val store = InMemoryCursorStore(liveLease = lease1)
            val transport = InMemoryTransport()
            transport.pushResult = PushBatchResult(listOf(PushOutcome.Accepted("P1", 10L)))
            storage.beforeClaim = {
                store.liveLease = lease2
                storage.liveLease = lease2
            }

            val summary = phase(storage, transport, cursorStore = store).run(testScope)

            assertEquals(0, summary.processed)
            assertEquals(1, storage.staleClaimRejections)
            assertTrue(transport.pushCalls.isEmpty())
            assertTrue(storage.settleCalls.isEmpty())
            assertTrue(storage.releaseCalls.isEmpty())
            assertTrue("P1" in storage.outbox)
            assertTrue("P1" !in storage.claimed)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals("P1", shadow.inFlightPatchId)
            assertEquals(1L, shadow.confirmedVersion)

            storage.beforeClaim = null
            transport.liveLease = lease2
            val secondStore = InMemoryCursorStore(liveLease = lease2)
            val second = phase(storage, transport, cursorStore = secondStore).run(testScope)

            assertEquals(1, second.processed)
            assertEquals(1, second.accepted)
            assertTrue("P1" !in storage.outbox)
            val updated = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals(null, updated.inFlightPatchId)
            assertEquals(10L, updated.confirmedVersion)
        }

    @Test
    fun releaseClaimsRejectsStaleLeaseAtStorageBoundaryAndPreservesNewIncarnationClaims() =
        runTest {
            val lease1 = TestLease("inc-1")
            val lease2 = TestLease("inc-2")
            val storage = InMemoryStorage()
            storage.liveLease = lease1
            seedPending(storage, "P1", docId = "doc-1")
            val store = InMemoryCursorStore(liveLease = lease1)
            val transport = InMemoryTransport()
            transport.liveLease = lease1
            transport.pushResult = PushBatchResult(listOf(PushOutcome.Accepted("P1", 10L)))
            storage.beforeRelease = {
                store.liveLease = lease2
                storage.liveLease = lease2
                storage.claimed.clear()
                storage.claimed.add("P1")
            }

            val summary = phase(storage, transport, cursorStore = store).run(testScope)

            assertEquals(1, summary.processed)
            assertEquals(1, summary.accepted)
            assertEquals(1, storage.staleReleaseRejections)
            assertTrue(storage.releaseCalls.any { "P1" in it.second })
            assertTrue("P1" in storage.claimed)
            assertTrue("P1" !in storage.outbox)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals(null, shadow.inFlightPatchId)
            assertEquals(10L, shadow.confirmedVersion)
        }

    @Test
    fun staleLeaseAtPushShelveBoundaryDoesNotDeadLetterAndPreservesNewIncarnationClaims() =
        runTest {
            val lease1 = TestLease("inc-1")
            val lease2 = TestLease("inc-2")
            val storage = InMemoryStorage()
            storage.liveLease = lease1
            seedPending(storage, "P1", docId = "doc-1")
            val store = InMemoryCursorStore(liveLease = lease1)
            val transport = InMemoryTransport()
            transport.liveLease = lease1
            transport.pushResult =
                PushBatchResult(listOf(PushOutcome.TerminalRejected("P1", "too_old")))
            storage.beforeShelve = {
                store.liveLease = lease2
                storage.liveLease = lease2
                storage.claimed.clear()
                storage.claimed.add("P1")
            }

            val summary = phase(storage, transport, cursorStore = store).run(testScope)

            assertEquals(1, summary.processed)
            assertEquals(0, summary.accepted)
            assertEquals(0, summary.retried)
            assertEquals(0, summary.deadLettered)
            assertEquals(1, storage.staleShelveRejections)
            assertEquals(1, storage.staleReleaseRejections)
            assertTrue(storage.deadLetters.isEmpty())
            assertTrue(storage.shelveCalls.isEmpty())
            assertTrue(storage.releaseCalls.any { "P1" in it.second })
            assertTrue("P1" in storage.outbox)
            assertTrue("P1" in storage.claimed)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals("P1", shadow.inFlightPatchId)
            assertEquals(1L, shadow.confirmedVersion)
        }

    @Test
    fun diagnosticsAssertionErrorIsNotSuppressed() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1")
            transport.pushResult = PushBatchResult(listOf(PushOutcome.Accepted("P1", 10L)))
            val observerFailure = AssertionError("diagnostics assertion")
            val diagnostics =
                object : SyncDiagnostics {
                    override fun record(event: SyncDiagnosticEvent): Unit = throw observerFailure
                }

            val thrown =
                assertFailsWith<AssertionError> {
                    phase(storage, transport, diagnostics = diagnostics).run(testScope)
                }

            assertTrue(thrown === observerFailure)
            assertEquals(1, storage.settleCalls.size)
            assertTrue("P1" !in storage.outbox)
            assertTrue(storage.releaseCalls.isNotEmpty())
        }
}
