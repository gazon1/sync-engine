package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.DeadLetterKind
import io.github.gazon1.syncengine.contract.PushBatchResult
import io.github.gazon1.syncengine.contract.PushOutcome
import io.github.gazon1.syncengine.contract.SyncDiagnosticEvent
import io.github.gazon1.syncengine.contract.SyncDiagnostics
import io.github.gazon1.syncengine.contract.SyncInFlightMarker
import io.github.gazon1.syncengine.contract.SyncScopeLease
import io.github.gazon1.syncengine.contract.SyncValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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
    fun settlementMarkerMapIsKeyedByOperationIdentityAndCarriesTheClaimedPatchId() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1")
            seedPending(storage, "P2", docId = "doc-2")
            transport.pushHandler = {
                PushBatchResult(
                    listOf(
                        PushOutcome.Accepted("P1", 1L),
                        PushOutcome.Conflict("P2", 2L),
                    ),
                )
            }

            phase(storage, transport).run(testScope)

            val settle = storage.settleCalls.single()
            // The key is the stable operation identity; the value is the exact
            // marker the shadow of that patch must carry.
            assertEquals(setOf("P1", "P2"), settle.expectedMarkers.keys)
            assertEquals(SyncInFlightMarker("P1"), settle.expectedMarkers["P1"])
            assertEquals(SyncInFlightMarker("P2"), settle.expectedMarkers["P2"])
            assertEquals(
                mapOf("P1" to testScope, "P2" to testScope),
                settle.recordScopes,
            )
        }

    @Test
    fun settlementWithMarkerDifferentFromTheShadowMarkerIsSkippedWithoutMutatingState() =
        runTest {
            val storage = InMemoryStorage()
            // The engine always submits the claimed patch id as the marker, so the
            // only way the markers differ is a newer in-flight patch of the same
            // document: the shadow carries P2 while the response settles P1.
            seedPending(storage, "P1", docId = "doc-1", inFlight = "P2")

            storage.settlePushOutcomes(
                scope = testScope,
                outcomes = listOf(PushOutcome.Accepted("P1", 5L)),
                expectedInFlightMarkers = mapOf("P1" to SyncInFlightMarker("P1")),
                recordScopes = mapOf("P1" to testScope),
                lease = TestLease("inc-1"),
            )

            assertEquals(listOf("P1"), storage.guardedSkips)
            assertTrue("P1" in storage.outbox)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            // The newer in-flight marker is not cleared by the older response.
            assertEquals("P2", shadow.inFlightPatchId)
            // The confirmed state is untouched by a skipped settlement.
            assertEquals(1L, shadow.confirmedVersion)
        }

    @Test
    fun acceptedOutcomeSettlesShadowCarryingTheClaimedPatchId() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            // The adapter stores the claimed patch id in the shadow's in-flight
            // marker; that is the marker the engine submits for this patch.
            seedPending(storage, "P1", docId = "doc-1", inFlight = "P1")
            transport.pushResult = PushBatchResult(listOf(PushOutcome.Accepted("P1", 42L)))

            val summary = phase(storage, transport).run(testScope)

            assertEquals(1, summary.accepted)
            val settle = storage.settleCalls.single()
            assertEquals(SyncInFlightMarker("P1"), settle.expectedMarkers["P1"])
            assertTrue(storage.guardedSkips.isEmpty())
            assertTrue("P1" !in storage.outbox)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals(null, shadow.inFlightPatchId)
            assertEquals(42L, shadow.confirmedVersion)
        }

    @Test
    fun settlementWithoutMarkerEntryIsSkippedWithoutMutatingState() =
        runTest {
            val storage = InMemoryStorage()
            seedPending(storage, "P1", docId = "doc-1")

            storage.settlePushOutcomes(
                scope = testScope,
                outcomes = listOf(PushOutcome.Accepted("P1", 5L)),
                expectedInFlightMarkers = emptyMap(),
                recordScopes = mapOf("P1" to testScope),
                lease = TestLease("inc-1"),
            )

            assertEquals(listOf("P1"), storage.guardedSkips)
            assertTrue("P1" in storage.outbox)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals("P1", shadow.inFlightPatchId)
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
            val expectedMarkers =
                mapOf(
                    "P1" to SyncInFlightMarker("P1"),
                    "P2" to SyncInFlightMarker("P2"),
                    "P3" to SyncInFlightMarker("P3"),
                )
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
                outboxRecord("P-account", scope = testAccountScope, documentId = "doc-account"),
            )
            storage.seedShadow(
                shadowRecord(
                    scope = testAccountScope,
                    documentId = "doc-account",
                    inFlightPatchId = "P-account",
                ),
            )
            transport.pushHandler = {
                PushBatchResult(listOf(PushOutcome.Accepted("P-account", 1L)))
            }

            phase(storage, transport).run(testAccountScope)

            val sent = transport.pushCalls.single().single()
            assertEquals("P-account", sent.patch.patchId)
            assertEquals(testAccountScope, sent.scope)
            assertEquals("", sent.scope.profileId)
            assertEquals(testAccountScope, transport.pushScopes.single())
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
    fun staleAcceptedResponseCannotSettleShadowWithNullInFlightMarker() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1", attempt = 2)
            transport.pushHandler = {
                val key = storage.shadowKey(testScope, "Task", "doc-1")
                val current = storage.shadows[key]!!
                storage.shadows[key] = current.copy(inFlightPatchId = null)
                PushBatchResult(listOf(PushOutcome.Accepted("P1", 99L)))
            }

            phase(storage, transport).run(testScope)

            assertTrue("P1" in storage.guardedSkips)
            assertTrue("P1" in storage.outbox)
            assertEquals(2, storage.outbox["P1"]!!.attempt)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals(null, shadow.inFlightPatchId)
            assertEquals(1L, shadow.confirmedVersion)
            assertTrue(storage.deadLetters.isEmpty())
        }

    @Test
    fun staleAcceptedResponseWithoutOutboxRecordDoesNotTouchShadow() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1")
            transport.pushHandler = {
                storage.outbox.remove("P1")
                PushBatchResult(listOf(PushOutcome.Accepted("P1", 99L)))
            }

            phase(storage, transport).run(testScope)

            assertTrue("P1" in storage.guardedSkips)
            assertTrue("P1" !in storage.outbox)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals("P1", shadow.inFlightPatchId)
            assertEquals(1L, shadow.confirmedVersion)
            assertTrue(storage.deadLetters.isEmpty())
        }

    @Test
    fun staleAcceptedResponseWithoutShadowCannotRemoveOutboxRecord() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1", attempt = 1)
            transport.pushHandler = {
                storage.shadows.remove(storage.shadowKey(testScope, "Task", "doc-1"))
                PushBatchResult(listOf(PushOutcome.Accepted("P1", 99L)))
            }

            phase(storage, transport).run(testScope)

            assertTrue("P1" in storage.guardedSkips)
            assertTrue("P1" in storage.outbox)
            assertEquals(1, storage.outbox["P1"]!!.attempt)
            assertEquals(
                null,
                storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")],
            )
            assertTrue(storage.deadLetters.isEmpty())
        }

    @Test
    fun staleConflictResponseWithMismatchedMarkerDoesNotClearShadowOrOutbox() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1")
            transport.pushHandler = {
                val key = storage.shadowKey(testScope, "Task", "doc-1")
                val current = storage.shadows[key]!!
                storage.shadows[key] = current.copy(inFlightPatchId = "P2")
                PushBatchResult(listOf(PushOutcome.Conflict("P1", 50L)))
            }

            phase(storage, transport).run(testScope)

            assertTrue("P1" in storage.guardedSkips)
            assertTrue("P1" in storage.outbox)
            assertEquals(0, storage.outbox["P1"]!!.attempt)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals("P2", shadow.inFlightPatchId)
            assertEquals(1L, shadow.confirmedVersion)
            assertTrue(storage.deadLetters.isEmpty())
        }

    @Test
    fun staleMixedScopeResponseDoesNotAffectValidNeighborRecord() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", scope = testScope, docId = "doc-profile", attempt = 1)
            seedPending(storage, "A1", scope = testAccountScope, docId = "doc-account")
            transport.pushHandler = {
                val key = storage.shadowKey(testScope, "Task", "doc-profile")
                val current = storage.shadows[key]!!
                storage.shadows[key] = current.copy(inFlightPatchId = null)
                PushBatchResult(
                    listOf(
                        PushOutcome.Accepted("P1", 99L),
                        PushOutcome.Accepted("A1", 20L),
                    ),
                )
            }

            phase(storage, transport).run(testScope)

            assertTrue("P1" in storage.guardedSkips)
            assertTrue("A1" !in storage.guardedSkips)
            assertTrue("P1" in storage.outbox)
            assertEquals(testScope, storage.outbox["P1"]!!.scope)
            assertEquals(1, storage.outbox["P1"]!!.attempt)
            assertTrue("A1" !in storage.outbox)
            val profileShadow =
                storage.shadows[
                    storage.shadowKey(
                        testScope,
                        "Task",
                        "doc-profile",
                    ),
                ]!!
            assertEquals(null, profileShadow.inFlightPatchId)
            assertEquals(1L, profileShadow.confirmedVersion)
            val accountShadow =
                storage.shadows[
                    storage.shadowKey(
                        testAccountScope,
                        "Task",
                        "doc-account",
                    ),
                ]!!
            assertEquals(null, accountShadow.inFlightPatchId)
            assertEquals(20L, accountShadow.confirmedVersion)
            assertTrue(storage.deadLetters.isEmpty())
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
    fun cancellationAtClaimBoundaryReleasesClaimedRecordsAndPreservesOutbox() =
        runTest {
            val lease = TestLease("inc-1")
            val storage = InMemoryStorage()
            storage.liveLease = lease
            val transport = InMemoryTransport()
            transport.liveLease = lease
            val store = InMemoryCursorStore(liveLease = lease)
            seedPending(storage, "P1", scope = testScope, docId = "doc-profile")
            seedPending(storage, "A1", scope = testAccountScope, docId = "doc-account")
            val claimGate = CompletableDeferred<Unit>()
            storage.onClaim = { claimGate.await() }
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
            assertTrue("A1" in storage.claimed)

            job.cancel()
            runCurrent()
            claimGate.complete(Unit)
            job.join()

            val error = observed.await()
            assertTrue(error is CancellationException)
            assertTrue(storage.claimed.isEmpty())
            assertTrue(storage.releaseCalls.any { it.second.containsAll(listOf("P1", "A1")) })
            assertEquals(0, storage.staleReleaseRejections)
            assertTrue("P1" in storage.outbox)
            assertTrue("A1" in storage.outbox)
            assertEquals(testScope, storage.outbox["P1"]!!.scope)
            assertEquals(testAccountScope, storage.outbox["A1"]!!.scope)
            assertEquals(0, storage.outbox["P1"]!!.attempt)
            assertEquals(0, storage.outbox["A1"]!!.attempt)
            val profileShadow =
                storage.shadows[
                    storage.shadowKey(
                        testScope,
                        "Task",
                        "doc-profile",
                    ),
                ]!!
            assertEquals("P1", profileShadow.inFlightPatchId)
            assertEquals(1L, profileShadow.confirmedVersion)
            val accountShadow =
                storage.shadows[storage.shadowKey(testAccountScope, "Task", "doc-account")]!!
            assertEquals("A1", accountShadow.inFlightPatchId)
            assertEquals(1L, accountShadow.confirmedVersion)
            assertTrue(storage.settleCalls.isEmpty())
            assertTrue(storage.deadLetters.isEmpty())
            assertTrue(storage.shelveCalls.isEmpty())
            assertTrue(transport.pushCalls.isEmpty())
            assertTrue(transport.pushLeases.isEmpty())
        }

    @Test
    fun cancellationImmediatelyAfterClaimReleasesClaimsWithoutPushOrSettlement() =
        runTest {
            val lease = TestLease("inc-1")
            val storage = InMemoryStorage()
            storage.liveLease = lease
            val transport = InMemoryTransport()
            transport.liveLease = lease
            val store = InMemoryCursorStore(liveLease = lease)
            seedPending(storage, "P1", scope = testScope, docId = "doc-profile")
            seedPending(storage, "A1", scope = testAccountScope, docId = "doc-account")

            var job: Job? = null
            var observed: Throwable? = null
            var completed = false
            storage.onClaim = { job?.cancel() }
            job =
                launch {
                    try {
                        phase(storage, transport, cursorStore = store).run(testScope)
                        completed = true
                    } catch (error: Throwable) {
                        observed = error
                    }
                }
            job.join()

            assertFalse(completed)
            assertTrue(observed is CancellationException)
            assertTrue(storage.claimed.isEmpty())
            assertTrue(storage.releaseCalls.any { it.second.containsAll(listOf("P1", "A1")) })
            assertTrue("P1" in storage.outbox)
            assertTrue("A1" in storage.outbox)
            assertEquals(testScope, storage.outbox["P1"]!!.scope)
            assertEquals(testAccountScope, storage.outbox["A1"]!!.scope)
            assertEquals(0, storage.outbox["P1"]!!.attempt)
            assertEquals(0, storage.outbox["A1"]!!.attempt)
            val profileShadow =
                storage.shadows[
                    storage.shadowKey(
                        testScope,
                        "Task",
                        "doc-profile",
                    ),
                ]!!
            assertEquals("P1", profileShadow.inFlightPatchId)
            val accountShadow =
                storage.shadows[storage.shadowKey(testAccountScope, "Task", "doc-account")]!!
            assertEquals("A1", accountShadow.inFlightPatchId)
            assertTrue(storage.settleCalls.isEmpty())
            assertTrue(storage.deadLetters.isEmpty())
            assertTrue(storage.shelveCalls.isEmpty())
            assertTrue(transport.pushCalls.isEmpty())
            assertTrue(transport.pushLeases.isEmpty())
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
            assertEquals(
                mapOf("P1" to SyncInFlightMarker("P1"), "P2" to SyncInFlightMarker("P2")),
                settle.expectedMarkers,
            )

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
            assertEquals(
                mapOf("P1" to SyncInFlightMarker("P1"), "P2" to SyncInFlightMarker("P2")),
                settle.expectedMarkers,
            )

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
            // The phase emits one event per boundary it owns (claim, transport,
            // settlement), and every one of them reaches the failing observer.
            assertTrue(recordCalls > 1, "the observer was called $recordCalls times")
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
    fun profileAndSameOwnerAccountScopeRecordsTravelTogetherInOneBatch() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", scope = testScope, docId = "doc-profile")
            seedPending(storage, "A1", scope = testAccountScope, docId = "doc-account")
            transport.pushResult =
                PushBatchResult(
                    listOf(
                        PushOutcome.Accepted("P1", 10L),
                        PushOutcome.Accepted("A1", 20L),
                    ),
                )

            val summary = phase(storage, transport).run(testScope)

            assertEquals(2, summary.processed)
            assertEquals(2, summary.accepted)
            assertEquals(1, transport.pushCalls.size)
            assertEquals(
                listOf("P1", "A1"),
                transport.pushCalls.single().map { it.patch.patchId },
            )
            assertEquals(1, storage.settleCalls.size)
            val expectedScopes = mapOf("P1" to testScope, "A1" to testAccountScope)
            assertEquals(expectedScopes, storage.settleCalls.single().recordScopes)
            assertEquals(expectedScopes, storage.releaseScopes.last())
            assertTrue("P1" !in storage.outbox)
            assertTrue("A1" !in storage.outbox)
            val profileShadow =
                storage.shadows[
                    storage.shadowKey(
                        testScope,
                        "Task",
                        "doc-profile",
                    ),
                ]!!
            assertEquals(null, profileShadow.inFlightPatchId)
            assertEquals(10L, profileShadow.confirmedVersion)
            val accountShadow =
                storage.shadows[storage.shadowKey(testAccountScope, "Task", "doc-account")]!!
            assertEquals(null, accountShadow.inFlightPatchId)
            assertEquals(20L, accountShadow.confirmedVersion)
            assertTrue(storage.releaseCalls.any { it.second.containsAll(listOf("P1", "A1")) })
        }

    @Test
    fun combinedBatchLimitAppliesAcrossProfileThenAccountScope() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", scope = testScope, docId = "doc-p1")
            seedPending(storage, "P2", scope = testScope, docId = "doc-p2")
            seedPending(storage, "A1", scope = testAccountScope, docId = "doc-a1")
            transport.pushResult =
                PushBatchResult(
                    listOf(
                        PushOutcome.Accepted("P1", 10L),
                        PushOutcome.Accepted("P2", 20L),
                    ),
                )

            val summary =
                PushPhase(
                    transport,
                    storage,
                    InMemoryCursorStore(liveLease = TestLease("inc-1")),
                    MutableWallClock(),
                    batchLimit = 2,
                ).run(testScope)

            assertEquals(2, summary.processed)
            assertEquals(2, summary.accepted)
            assertEquals(
                listOf("P1", "P2"),
                transport.pushCalls.single().map { it.patch.patchId },
            )
            assertTrue("A1" in storage.outbox)
            assertTrue("A1" !in storage.claimed)
            assertEquals(
                mapOf("P1" to testScope, "P2" to testScope),
                storage.settleCalls.single().recordScopes,
            )
        }

    @Test
    fun otherOwnerAndOtherProfileRecordsAreExcludedFromProfileCycle() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", scope = testScope, docId = "doc-profile")
            seedPending(storage, "A1", scope = testAccountScope, docId = "doc-account")
            seedPending(
                storage,
                "X1",
                scope = otherOwnerAccountScope,
                docId = "doc-other-owner",
            )
            seedPending(
                storage,
                "P-other-profile",
                scope = otherProfileSameOwnerScope,
                docId = "doc-other-profile",
            )
            transport.pushResult =
                PushBatchResult(
                    listOf(
                        PushOutcome.Accepted("P1", 10L),
                        PushOutcome.Accepted("A1", 20L),
                    ),
                )

            val summary = phase(storage, transport).run(testScope)

            assertEquals(2, summary.processed)
            assertEquals(2, summary.accepted)
            assertEquals(
                listOf("P1", "A1"),
                transport.pushCalls.single().map { it.patch.patchId },
            )
            assertTrue("X1" in storage.outbox)
            assertTrue("P-other-profile" in storage.outbox)
            assertTrue("X1" !in storage.claimed)
            assertTrue("P-other-profile" !in storage.claimed)
            val otherOwnerShadow =
                storage.shadows[
                    storage.shadowKey(
                        otherOwnerAccountScope,
                        "Task",
                        "doc-other-owner",
                    ),
                ]!!
            assertEquals("X1", otherOwnerShadow.inFlightPatchId)
            val otherProfileShadow =
                storage.shadows[
                    storage.shadowKey(
                        otherProfileSameOwnerScope,
                        "Task",
                        "doc-other-profile",
                    ),
                ]!!
            assertEquals("P-other-profile", otherProfileShadow.inFlightPatchId)
        }

    @Test
    fun acceptedAccountScopePatchUpdatesAccountShadowAndLeavesProfileShadowUntouched() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", scope = testScope, docId = "shared-doc")
            seedPending(storage, "A1", scope = testAccountScope, docId = "shared-doc")
            transport.pushResult =
                PushBatchResult(
                    listOf(
                        PushOutcome.DeliveryUnknown("P1", "timeout"),
                        PushOutcome.Accepted("A1", 20L),
                    ),
                )

            val summary = phase(storage, transport).run(testScope)

            assertEquals(2, summary.processed)
            assertEquals(1, summary.accepted)
            assertEquals(1, summary.retried)
            val profileShadow =
                storage.shadows[
                    storage.shadowKey(
                        testScope,
                        "Task",
                        "shared-doc",
                    ),
                ]!!
            assertEquals("P1", profileShadow.inFlightPatchId)
            assertEquals(1L, profileShadow.confirmedVersion)
            val accountShadow =
                storage.shadows[storage.shadowKey(testAccountScope, "Task", "shared-doc")]!!
            assertEquals(null, accountShadow.inFlightPatchId)
            assertEquals(20L, accountShadow.confirmedVersion)
            assertTrue("P1" in storage.outbox)
            assertEquals(testScope, storage.outbox["P1"]!!.scope)
            assertEquals(1, storage.outbox["P1"]!!.attempt)
            assertTrue("A1" !in storage.outbox)
        }

    @Test
    fun terminalRejectionForAccountScopePatchDeadLettersUnderOriginalScope() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "A1", scope = testAccountScope, docId = "doc-account")
            transport.pushResult =
                PushBatchResult(
                    listOf(PushOutcome.TerminalRejected("A1", "too_old")),
                )

            val summary = phase(storage, transport).run(testScope)

            assertEquals(1, summary.processed)
            assertEquals(1, summary.deadLettered)
            assertTrue(storage.settleCalls.isEmpty())
            val dead = storage.deadLetters.single()
            assertEquals("A1", dead.operationId)
            assertEquals(testAccountScope, dead.scope)
            assertEquals(DeadLetterKind.TERMINAL_OUTBOUND_REJECTION, dead.kind)
            assertEquals("too_old", dead.reasonCode)
            assertTrue("A1" !in storage.outbox)
        }

    @Test
    fun retryBudgetExhaustionForAccountScopePatchDeadLettersUnderOriginalScope() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(
                storage,
                "A-exhausted",
                scope = testAccountScope,
                docId = "doc-account",
                attempt = 2,
            )
            transport.pushResult =
                PushBatchResult(
                    listOf(PushOutcome.RetryableFailure("A-exhausted", "busy")),
                )

            val summary = phase(storage, transport, maxAttempts = 3).run(testScope)

            assertEquals(1, summary.processed)
            assertEquals(0, summary.retried)
            assertEquals(1, summary.deadLettered)
            assertTrue(storage.settleCalls.isEmpty())
            val dead = storage.deadLetters.single()
            assertEquals("A-exhausted", dead.operationId)
            assertEquals(testAccountScope, dead.scope)
            assertEquals(DeadLetterKind.RETRY_BUDGET_EXHAUSTED, dead.kind)
            assertEquals("busy", dead.reasonCode)
            assertTrue("A-exhausted" !in storage.outbox)
        }

    @Test
    fun terminalRejectionForAccountScopePatchDeadLettersWithProfileCycleContext() =
        runTest {
            val lease = TestLease("inc-terminal")
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease)
            seedPending(storage, "A-term", scope = testAccountScope, docId = "doc-account")
            transport.pushResult =
                PushBatchResult(
                    listOf(PushOutcome.TerminalRejected("A-term", "too_old")),
                )

            val summary = phase(storage, transport, cursorStore = store).run(testScope)

            assertEquals(1, summary.processed)
            assertEquals(1, summary.deadLettered)
            assertTrue(storage.settleCalls.isEmpty())
            val dead = storage.deadLetters.single()
            assertEquals(testAccountScope, dead.scope)
            assertEquals("Task", dead.documentType)
            assertEquals("doc-account", dead.documentId)
            assertEquals("A-term", dead.operationId)
            assertEquals(1, dead.attempts)
            assertEquals(testScope, storage.shelveScopes.single())
            assertEquals(lease, storage.shelveLeases.single())
            assertTrue("A-term" !in storage.outbox)
        }

    @Test
    fun retryBudgetExhaustionForAccountScopePatchDeadLettersWithProfileCycleContext() =
        runTest {
            val lease = TestLease("inc-budget")
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease)
            seedPending(
                storage,
                "A-budget",
                scope = testAccountScope,
                docId = "doc-account",
                attempt = 2,
            )
            transport.pushResult =
                PushBatchResult(
                    listOf(PushOutcome.RetryableFailure("A-budget", "busy")),
                )

            val summary =
                phase(
                    storage,
                    transport,
                    cursorStore = store,
                    maxAttempts = 3,
                ).run(testScope)

            assertEquals(1, summary.processed)
            assertEquals(1, summary.deadLettered)
            assertTrue(storage.settleCalls.isEmpty())
            val dead = storage.deadLetters.single()
            assertEquals(testAccountScope, dead.scope)
            assertEquals("Task", dead.documentType)
            assertEquals("doc-account", dead.documentId)
            assertEquals("A-budget", dead.operationId)
            assertEquals(3, dead.attempts)
            assertEquals(testScope, storage.shelveScopes.single())
            assertEquals(lease, storage.shelveLeases.single())
            assertTrue("A-budget" !in storage.outbox)
        }

    @Test
    fun retryableAndUnknownOutcomesPreserveIdentityScopeAndAttemptsAcrossScopes() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", scope = testScope, docId = "doc-profile")
            seedPending(storage, "A1", scope = testAccountScope, docId = "doc-account")
            transport.pushResult =
                PushBatchResult(
                    listOf(
                        PushOutcome.RetryableFailure("P1", "busy"),
                        PushOutcome.DeliveryUnknown("A1", "timeout"),
                    ),
                )

            val summary = phase(storage, transport).run(testScope)

            assertEquals(2, summary.processed)
            assertEquals(0, summary.accepted)
            assertEquals(2, summary.retried)
            assertEquals(0, summary.deadLettered)
            assertEquals(1, storage.settleCalls.size)
            assertEquals(
                mapOf("P1" to testScope, "A1" to testAccountScope),
                storage.settleCalls.single().recordScopes,
            )
            assertEquals(
                listOf("P1", "A1"),
                storage.settleCalls
                    .single()
                    .outcomes
                    .map { it.patchId },
            )
            assertTrue("P1" in storage.outbox)
            assertTrue("A1" in storage.outbox)
            assertEquals(testScope, storage.outbox["P1"]!!.scope)
            assertEquals(testAccountScope, storage.outbox["A1"]!!.scope)
            assertEquals(1, storage.outbox["P1"]!!.attempt)
            assertEquals(1, storage.outbox["A1"]!!.attempt)
            val profileShadow =
                storage.shadows[
                    storage.shadowKey(
                        testScope,
                        "Task",
                        "doc-profile",
                    ),
                ]!!
            assertEquals("P1", profileShadow.inFlightPatchId)
            val accountShadow =
                storage.shadows[storage.shadowKey(testAccountScope, "Task", "doc-account")]!!
            assertEquals("A1", accountShadow.inFlightPatchId)
            assertTrue(storage.deadLetters.isEmpty())
        }

    @Test
    fun mixedScopeDeliveryUnknownRetainsOriginalScopesForSafeRetry() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", scope = testScope, docId = "doc-profile")
            seedPending(storage, "A1", scope = testAccountScope, docId = "doc-account")
            transport.pushException = RuntimeException("timeout after send")
            transport.pushResult =
                PushBatchResult(
                    listOf(
                        PushOutcome.Accepted("P1", 10L),
                        PushOutcome.Accepted("A1", 20L),
                    ),
                )

            val first = phase(storage, transport).run(testScope)

            assertEquals(2, first.processed)
            assertEquals(0, first.accepted)
            assertEquals(2, first.retried)
            assertEquals(0, first.deadLettered)
            assertTrue("P1" in storage.outbox)
            assertTrue("A1" in storage.outbox)
            assertEquals(testScope, storage.outbox["P1"]!!.scope)
            assertEquals(testAccountScope, storage.outbox["A1"]!!.scope)
            assertEquals(1, storage.outbox["P1"]!!.attempt)
            assertEquals(1, storage.outbox["A1"]!!.attempt)
            assertTrue(storage.deadLetters.isEmpty())

            transport.pushException = null
            val second = phase(storage, transport).run(testScope)

            assertEquals(2, second.processed)
            assertEquals(2, second.accepted)
            assertTrue("P1" !in storage.outbox)
            assertTrue("A1" !in storage.outbox)
            val profileShadow =
                storage.shadows[
                    storage.shadowKey(
                        testScope,
                        "Task",
                        "doc-profile",
                    ),
                ]!!
            assertEquals(null, profileShadow.inFlightPatchId)
            assertEquals(10L, profileShadow.confirmedVersion)
            val accountShadow =
                storage.shadows[storage.shadowKey(testAccountScope, "Task", "doc-account")]!!
            assertEquals(null, accountShadow.inFlightPatchId)
            assertEquals(20L, accountShadow.confirmedVersion)
            assertEquals(2, transport.pushCalls.size)
        }

    @Test
    fun mixedBatchPartialOutcomesStayIsolatedAcrossProfileAndAccountScopes() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P-ok", scope = testScope, docId = "doc-p-ok")
            seedPending(storage, "P-unknown", scope = testScope, docId = "doc-p-unknown")
            seedPending(storage, "A-ok", scope = testAccountScope, docId = "doc-a-ok")
            seedPending(
                storage,
                "A-retry",
                scope = testAccountScope,
                docId = "doc-a-retry",
            )
            seedPending(
                storage,
                "A-terminal",
                scope = testAccountScope,
                docId = "doc-a-terminal",
            )
            transport.pushResult =
                PushBatchResult(
                    listOf(
                        PushOutcome.Accepted("P-ok", 10L),
                        PushOutcome.Accepted("A-ok", 20L),
                        PushOutcome.RetryableFailure("A-retry", "busy"),
                        PushOutcome.DeliveryUnknown("P-unknown", "timeout"),
                        PushOutcome.TerminalRejected("A-terminal", "too_old"),
                    ),
                )

            val summary = phase(storage, transport).run(testScope)

            assertEquals(5, summary.processed)
            assertEquals(2, summary.accepted)
            assertEquals(2, summary.retried)
            assertEquals(1, summary.deadLettered)
            assertEquals(
                listOf("P-ok", "P-unknown", "A-ok", "A-retry", "A-terminal"),
                transport.pushCalls.single().map { it.patch.patchId },
            )
            assertEquals(
                listOf("P-ok", "P-unknown", "A-ok", "A-retry"),
                storage.settleCalls
                    .single()
                    .outcomes
                    .map { it.patchId },
            )
            val expectedScopes =
                mapOf(
                    "P-ok" to testScope,
                    "P-unknown" to testScope,
                    "A-ok" to testAccountScope,
                    "A-retry" to testAccountScope,
                    "A-terminal" to testAccountScope,
                )
            assertEquals(expectedScopes, storage.settleCalls.single().recordScopes)
            assertEquals(expectedScopes, storage.releaseScopes.last())
            assertTrue("P-ok" !in storage.outbox)
            assertTrue("A-ok" !in storage.outbox)
            assertTrue("A-terminal" !in storage.outbox)
            assertEquals(testScope, storage.outbox["P-unknown"]!!.scope)
            assertEquals(1, storage.outbox["P-unknown"]!!.attempt)
            assertEquals(testAccountScope, storage.outbox["A-retry"]!!.scope)
            assertEquals(1, storage.outbox["A-retry"]!!.attempt)
            val profileOkShadow =
                storage.shadows[storage.shadowKey(testScope, "Task", "doc-p-ok")]!!
            assertEquals(null, profileOkShadow.inFlightPatchId)
            assertEquals(10L, profileOkShadow.confirmedVersion)
            val profileUnknownShadow =
                storage.shadows[
                    storage.shadowKey(
                        testScope,
                        "Task",
                        "doc-p-unknown",
                    ),
                ]!!
            assertEquals("P-unknown", profileUnknownShadow.inFlightPatchId)
            val accountOkShadow =
                storage.shadows[storage.shadowKey(testAccountScope, "Task", "doc-a-ok")]!!
            assertEquals(null, accountOkShadow.inFlightPatchId)
            assertEquals(20L, accountOkShadow.confirmedVersion)
            val accountRetryShadow =
                storage.shadows[
                    storage.shadowKey(
                        testAccountScope,
                        "Task",
                        "doc-a-retry",
                    ),
                ]!!
            assertEquals("A-retry", accountRetryShadow.inFlightPatchId)
            val dead = storage.deadLetters.single()
            assertEquals("A-terminal", dead.operationId)
            assertEquals(testAccountScope, dead.scope)
            assertEquals(DeadLetterKind.TERMINAL_OUTBOUND_REJECTION, dead.kind)
            assertTrue(
                storage.releaseCalls.any {
                    it.second.containsAll(
                        listOf("P-ok", "P-unknown", "A-ok", "A-retry", "A-terminal"),
                    )
                },
            )
        }

    @Test
    fun staleLeaseAtMixedScopeSettlementBoundaryLeavesBothScopesUnchanged() =
        runTest {
            val lease1 = TestLease("inc-1")
            val lease2 = TestLease("inc-2")
            val storage = InMemoryStorage()
            storage.liveLease = lease1
            seedPending(storage, "P1", scope = testScope, docId = "doc-profile")
            seedPending(storage, "A1", scope = testAccountScope, docId = "doc-account")
            val store = InMemoryCursorStore(liveLease = lease1)
            val transport = InMemoryTransport()
            transport.liveLease = lease1
            transport.pushResult =
                PushBatchResult(
                    listOf(
                        PushOutcome.Accepted("P1", 10L),
                        PushOutcome.Accepted("A1", 20L),
                    ),
                )
            storage.beforeSettle = {
                store.liveLease = lease2
                storage.liveLease = lease2
                storage.claimed.clear()
                storage.claimed.add("P1")
                storage.claimed.add("A1")
            }

            val summary = phase(storage, transport, cursorStore = store).run(testScope)

            assertEquals(2, summary.processed)
            assertEquals(0, summary.accepted)
            assertEquals(lease1, storage.settleCalls.single().lease)
            assertEquals(
                mapOf("P1" to testScope, "A1" to testAccountScope),
                storage.settleCalls.single().recordScopes,
            )
            assertEquals(
                mapOf("P1" to testScope, "A1" to testAccountScope),
                storage.releaseScopes.last(),
            )
            assertEquals(1, storage.staleSettleRejections)
            assertTrue("P1" in storage.outbox)
            assertTrue("A1" in storage.outbox)
            assertTrue("P1" in storage.claimed)
            assertTrue("A1" in storage.claimed)
            assertEquals(1, storage.staleReleaseRejections)
            assertTrue(storage.releaseCalls.any { it.second.containsAll(listOf("P1", "A1")) })
            val profileShadow =
                storage.shadows[
                    storage.shadowKey(
                        testScope,
                        "Task",
                        "doc-profile",
                    ),
                ]!!
            assertEquals("P1", profileShadow.inFlightPatchId)
            assertEquals(1L, profileShadow.confirmedVersion)
            val accountShadow =
                storage.shadows[storage.shadowKey(testAccountScope, "Task", "doc-account")]!!
            assertEquals("A1", accountShadow.inFlightPatchId)
            assertEquals(1L, accountShadow.confirmedVersion)
            assertTrue(storage.deadLetters.isEmpty())
        }

    @Test
    fun staleLeaseAtAccountShelveBoundaryDoesNotDeadLetterOrClearNewIncarnationClaims() =
        runTest {
            val lease1 = TestLease("inc-1")
            val lease2 = TestLease("inc-2")
            val storage = InMemoryStorage()
            storage.liveLease = lease1
            seedPending(storage, "A1", scope = testAccountScope, docId = "doc-account")
            val store = InMemoryCursorStore(liveLease = lease1)
            val transport = InMemoryTransport()
            transport.liveLease = lease1
            transport.pushResult =
                PushBatchResult(
                    listOf(PushOutcome.TerminalRejected("A1", "too_old")),
                )
            storage.beforeShelve = {
                store.liveLease = lease2
                storage.liveLease = lease2
                storage.claimed.clear()
                storage.claimed.add("A1")
            }

            val summary = phase(storage, transport, cursorStore = store).run(testScope)

            assertEquals(1, summary.processed)
            assertEquals(0, summary.deadLettered)
            assertEquals(1, storage.staleShelveRejections)
            assertEquals(1, storage.staleReleaseRejections)
            assertTrue(storage.deadLetters.isEmpty())
            assertTrue(storage.shelveCalls.isEmpty())
            assertTrue("A1" in storage.outbox)
            assertTrue("A1" in storage.claimed)
            assertTrue(storage.releaseCalls.any { it.second.contains("A1") })
            val accountShadow =
                storage.shadows[storage.shadowKey(testAccountScope, "Task", "doc-account")]!!
            assertEquals("A1", accountShadow.inFlightPatchId)
            assertEquals(1L, accountShadow.confirmedVersion)
        }

    @Test
    fun staleReleaseAtMixedScopeBoundaryPreservesNewIncarnationClaims() =
        runTest {
            val lease1 = TestLease("inc-1")
            val lease2 = TestLease("inc-2")
            val storage = InMemoryStorage()
            storage.liveLease = lease1
            seedPending(storage, "P1", scope = testScope, docId = "doc-profile")
            seedPending(storage, "A1", scope = testAccountScope, docId = "doc-account")
            val store = InMemoryCursorStore(liveLease = lease1)
            val transport = InMemoryTransport()
            transport.liveLease = lease1
            transport.pushResult =
                PushBatchResult(
                    listOf(
                        PushOutcome.Accepted("P1", 10L),
                        PushOutcome.Accepted("A1", 20L),
                    ),
                )
            storage.beforeRelease = {
                store.liveLease = lease2
                storage.liveLease = lease2
                storage.claimed.clear()
                storage.claimed.add("P1")
                storage.claimed.add("A1")
            }

            val summary = phase(storage, transport, cursorStore = store).run(testScope)

            assertEquals(2, summary.processed)
            assertEquals(2, summary.accepted)
            assertEquals(1, storage.staleReleaseRejections)
            assertEquals(
                mapOf("P1" to testScope, "A1" to testAccountScope),
                storage.releaseScopes.last(),
            )
            assertTrue(storage.releaseCalls.any { it.second.containsAll(listOf("P1", "A1")) })
            assertTrue("P1" in storage.claimed)
            assertTrue("A1" in storage.claimed)
            assertTrue("P1" !in storage.outbox)
            assertTrue("A1" !in storage.outbox)
            val profileShadow =
                storage.shadows[
                    storage.shadowKey(
                        testScope,
                        "Task",
                        "doc-profile",
                    ),
                ]!!
            assertEquals(null, profileShadow.inFlightPatchId)
            assertEquals(10L, profileShadow.confirmedVersion)
            val accountShadow =
                storage.shadows[storage.shadowKey(testAccountScope, "Task", "doc-account")]!!
            assertEquals(null, accountShadow.inFlightPatchId)
            assertEquals(20L, accountShadow.confirmedVersion)
        }

    @Test
    fun cancellationWithMixedScopesReleasesClaimsWithoutLosingOutboxWork() =
        runTest {
            val lease1 = TestLease("inc-1")
            val storage = InMemoryStorage()
            storage.liveLease = lease1
            seedPending(storage, "P1", scope = testScope, docId = "doc-profile")
            seedPending(storage, "A1", scope = testAccountScope, docId = "doc-account")
            val store = InMemoryCursorStore(liveLease = lease1)
            val transport = InMemoryTransport()
            transport.pushGate = CompletableDeferred()
            transport.liveLease = lease1

            val job = launch { phase(storage, transport, cursorStore = store).run(testScope) }
            runCurrent()
            assertTrue("P1" in storage.claimed)
            assertTrue("A1" in storage.claimed)

            job.cancel()
            job.join()

            assertTrue(storage.releaseCalls.any { it.second.containsAll(listOf("P1", "A1")) })
            assertTrue("P1" !in storage.claimed)
            assertTrue("A1" !in storage.claimed)
            assertTrue("P1" in storage.outbox)
            assertTrue("A1" in storage.outbox)
            assertEquals(testScope, storage.outbox["P1"]!!.scope)
            assertEquals(testAccountScope, storage.outbox["A1"]!!.scope)
        }

    @Test
    fun cancellationWithMixedScopesPreservesNewIncarnationClaims() =
        runTest {
            val lease1 = TestLease("inc-1")
            val lease2 = TestLease("inc-2")
            val storage = InMemoryStorage()
            storage.liveLease = lease1
            seedPending(storage, "P1", scope = testScope, docId = "doc-profile")
            seedPending(storage, "A1", scope = testAccountScope, docId = "doc-account")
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
            assertTrue("A1" in storage.claimed)

            store.liveLease = lease2
            storage.liveLease = lease2
            storage.claimed.clear()
            storage.claimed.add("P1")
            storage.claimed.add("A1")
            job.cancel()
            job.join()

            val error = observed.await()
            assertTrue(error is CancellationException)
            assertEquals(1, storage.staleReleaseRejections)
            assertTrue("P1" in storage.claimed)
            assertTrue("A1" in storage.claimed)
            assertTrue("P1" in storage.outbox)
            assertTrue("A1" in storage.outbox)
            assertTrue(storage.settleCalls.isEmpty())
            val profileShadow =
                storage.shadows[
                    storage.shadowKey(
                        testScope,
                        "Task",
                        "doc-profile",
                    ),
                ]!!
            assertEquals("P1", profileShadow.inFlightPatchId)
            val accountShadow =
                storage.shadows[storage.shadowKey(testAccountScope, "Task", "doc-account")]!!
            assertEquals("A1", accountShadow.inFlightPatchId)
        }

    @Test
    fun diagnosticsAssertionErrorIsNotSuppressed() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1")
            transport.pushResult = PushBatchResult(listOf(PushOutcome.Accepted("P1", 10L)))
            val observerFailure = AssertionError("diagnostics assertion")
            var recordCalls = 0
            val diagnostics =
                object : SyncDiagnostics {
                    override fun record(event: SyncDiagnosticEvent) {
                        recordCalls++
                        throw observerFailure
                    }
                }

            val thrown =
                assertFailsWith<AssertionError> {
                    phase(storage, transport, diagnostics = diagnostics).run(testScope)
                }

            assertTrue(thrown === observerFailure)
            // A fatal observer failure is not suppressed: it aborts the phase at
            // the first event, before the batch was claimed or sent. Nothing is
            // lost: the outbox record is untouched and no claim was taken.
            assertEquals(1, recordCalls)
            assertTrue(storage.settleCalls.isEmpty())
            assertTrue("P1" in storage.outbox)
            assertTrue(storage.releaseCalls.isEmpty())
        }

    @Test
    fun staleTerminalRejectedResponseCannotDeadLetterNewerShadow() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1", attempt = 1)
            transport.pushHandler = {
                val key = storage.shadowKey(testScope, "Task", "doc-1")
                val current = storage.shadows[key]!!
                storage.shadows[key] = current.copy(inFlightPatchId = "P2")
                PushBatchResult(listOf(PushOutcome.TerminalRejected("P1", "too_old")))
            }

            val summary = phase(storage, transport).run(testScope)

            assertEquals(1, summary.processed)
            assertEquals(0, summary.deadLettered)
            assertTrue(storage.deadLetters.isEmpty())
            assertTrue(storage.shelveCalls.isEmpty())
            assertTrue("P1" in storage.outbox)
            assertEquals(1, storage.outbox["P1"]!!.attempt)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals("P2", shadow.inFlightPatchId)
            assertEquals(1L, shadow.confirmedVersion)
        }

    @Test
    fun staleRetryBudgetExhaustionResponseCannotDeadLetterNewerShadow() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1", attempt = 2)
            transport.pushHandler = {
                val key = storage.shadowKey(testScope, "Task", "doc-1")
                val current = storage.shadows[key]!!
                storage.shadows[key] = current.copy(inFlightPatchId = "P2")
                PushBatchResult(listOf(PushOutcome.RetryableFailure("P1", "busy")))
            }

            val summary = phase(storage, transport, maxAttempts = 3).run(testScope)

            assertEquals(1, summary.processed)
            assertEquals(0, summary.deadLettered)
            assertTrue(storage.deadLetters.isEmpty())
            assertTrue(storage.shelveCalls.isEmpty())
            assertTrue("P1" in storage.outbox)
            assertEquals(2, storage.outbox["P1"]!!.attempt)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals("P2", shadow.inFlightPatchId)
            assertEquals(1L, shadow.confirmedVersion)
        }

    @Test
    fun shelvingWithMissingOutboxDoesNotMutateState() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1", attempt = 1)
            transport.pushHandler = {
                storage.outbox.remove("P1")
                PushBatchResult(listOf(PushOutcome.TerminalRejected("P1", "too_old")))
            }

            val summary = phase(storage, transport).run(testScope)

            assertEquals(0, summary.deadLettered)
            assertTrue(storage.deadLetters.isEmpty())
            assertTrue(storage.shelveCalls.isEmpty())
            assertTrue("P1" !in storage.outbox)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals("P1", shadow.inFlightPatchId)
            assertEquals(1L, shadow.confirmedVersion)
        }

    @Test
    fun shelvingWithMissingShadowDoesNotRemoveOutboxOrDeadLetter() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1", attempt = 1)
            transport.pushHandler = {
                storage.shadows.remove(storage.shadowKey(testScope, "Task", "doc-1"))
                PushBatchResult(listOf(PushOutcome.TerminalRejected("P1", "too_old")))
            }

            val summary = phase(storage, transport).run(testScope)

            assertEquals(0, summary.deadLettered)
            assertTrue(storage.deadLetters.isEmpty())
            assertTrue(storage.shelveCalls.isEmpty())
            assertTrue("P1" in storage.outbox)
            assertEquals(1, storage.outbox["P1"]!!.attempt)
            assertEquals(null, storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")])
        }

    @Test
    fun shelvingWithNullInFlightMarkerDoesNotDeadLetterOrRemoveOutbox() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1", attempt = 1)
            transport.pushHandler = {
                val key = storage.shadowKey(testScope, "Task", "doc-1")
                val current = storage.shadows[key]!!
                storage.shadows[key] = current.copy(inFlightPatchId = null)
                PushBatchResult(listOf(PushOutcome.TerminalRejected("P1", "too_old")))
            }

            val summary = phase(storage, transport).run(testScope)

            assertEquals(0, summary.deadLettered)
            assertTrue(storage.deadLetters.isEmpty())
            assertTrue(storage.shelveCalls.isEmpty())
            assertTrue("P1" in storage.outbox)
            assertEquals(1, storage.outbox["P1"]!!.attempt)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals(null, shadow.inFlightPatchId)
            assertEquals(1L, shadow.confirmedVersion)
        }

    @Test
    fun validOutboundShelvingStoresDeadLetterRemovesOutboxAndClearsMarker() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1", attempt = 1)
            transport.pushResult =
                PushBatchResult(listOf(PushOutcome.TerminalRejected("P1", "too_old")))

            val summary = phase(storage, transport).run(testScope)

            assertEquals(1, summary.processed)
            assertEquals(1, summary.deadLettered)
            val dead = storage.deadLetters.single()
            assertEquals("P1", dead.operationId)
            assertEquals(testScope, dead.scope)
            assertEquals(DeadLetterKind.TERMINAL_OUTBOUND_REJECTION, dead.kind)
            assertEquals("too_old", dead.reasonCode)
            assertTrue("P1" !in storage.outbox)
            assertTrue("P1" !in storage.claimed)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals(null, shadow.inFlightPatchId)
            assertEquals(1L, shadow.confirmedVersion)
        }

    @Test
    fun staleMixedScopeDeadLetterSkipsStaleOperationAndProcessesValidNeighbor() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", scope = testScope, docId = "doc-profile", attempt = 1)
            seedPending(storage, "A1", scope = testAccountScope, docId = "doc-account")
            transport.pushHandler = {
                val key = storage.shadowKey(testScope, "Task", "doc-profile")
                val current = storage.shadows[key]!!
                storage.shadows[key] = current.copy(inFlightPatchId = "P2")
                PushBatchResult(
                    listOf(
                        PushOutcome.TerminalRejected("P1", "too_old"),
                        PushOutcome.TerminalRejected("A1", "too_old"),
                    ),
                )
            }

            val summary = phase(storage, transport).run(testScope)

            assertEquals(2, summary.processed)
            assertEquals(1, summary.deadLettered)
            val dead = storage.deadLetters.single()
            assertEquals("A1", dead.operationId)
            assertEquals(testAccountScope, dead.scope)
            assertTrue("P1" in storage.outbox)
            assertEquals(1, storage.outbox["P1"]!!.attempt)
            assertTrue("A1" !in storage.outbox)
            val profileShadow =
                storage.shadows[
                    storage.shadowKey(
                        testScope,
                        "Task",
                        "doc-profile",
                    ),
                ]!!
            assertEquals("P2", profileShadow.inFlightPatchId)
            assertEquals(1L, profileShadow.confirmedVersion)
            val accountShadow =
                storage.shadows[storage.shadowKey(testAccountScope, "Task", "doc-account")]!!
            assertEquals(null, accountShadow.inFlightPatchId)
            assertEquals(1L, accountShadow.confirmedVersion)
        }

    @Test
    fun transportExceptionReasonCodeOmitsSecretText() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1")
            transport.pushException =
                RuntimeException("secret-token=top-secret https://example?token=top-secret")

            val summary = phase(storage, transport).run(testScope)

            assertEquals(1, summary.retried)
            val outcome =
                storage.settleCalls
                    .single()
                    .outcomes
                    .single()
            assertTrue(outcome is PushOutcome.DeliveryUnknown)
            assertEquals("transport-failure", outcome.reasonCode)
            assertFalse(outcome.reasonCode.contains("top-secret"))
        }

    @Test
    fun anEmptyOutboxProducesAZeroSummaryWithoutATransportCall() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()

            val summary = phase(storage, transport).run(testScope)

            // Nothing to push: the phase claims nothing and never calls the transport.
            assertEquals(PushSummary(0, 0, 0, 0, 0), summary)
            assertTrue(transport.pushCalls.isEmpty())
            assertTrue(storage.settleCalls.isEmpty())
        }

    @Test
    fun withoutALiveLeaseThePushDoesNothingAndClaimsNothing() =
        runTest {
            val storage = InMemoryStorage()
            val transport = InMemoryTransport()
            seedPending(storage, "P1", docId = "doc-1")
            // The scope has no live incarnation: there is no lease to work under.
            val cursorStore = InMemoryCursorStore(liveLease = null)

            val summary =
                PushPhase(
                    transport,
                    storage,
                    cursorStore,
                    MutableWallClock(),
                ).run(testScope)

            assertEquals(PushSummary(0, 0, 0, 0, 0), summary)
            assertTrue(transport.pushCalls.isEmpty())
            // The pending record is untouched: a dead scope loses no work.
            assertTrue("P1" in storage.outbox)
        }
}
