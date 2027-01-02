package io.github.gazon1.syncengine.contract

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PortContractTest {
    @Test
    fun enqueueWithShadowIsASingleOperationCarryingBothRecords() =
        runTest {
            val storage = RecordingStorage()
            val outbox = testOutbox()
            val shadow = testShadow()

            storage.enqueueWithShadow(outbox, shadow)

            assertEquals(1, storage.enqueueCalls.size)
            val (recordedOutbox, recordedShadow) = storage.enqueueCalls.single()
            assertSame(outbox, recordedOutbox)
            assertSame(shadow, recordedShadow)
            assertTrue(storage.settleCalls.isEmpty())
            assertTrue(storage.releaseCalls.isEmpty())
        }

    @Test
    fun cursorCommitWithTheCapturedLiveLeaseAdvancesTheCursor() =
        runTest {
            val lease = TestLease("inc-1")
            val store = FakeCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))

            val checkpoint = store.capture(testScope)
            assertNotNull(checkpoint)
            assertEquals(SyncCursor("c0"), checkpoint.cursor)
            assertSame(lease, checkpoint.lease)

            store.commit(checkpoint, SyncCursor("c1"))

            assertEquals(SyncCursor("c1"), store.committed)
            assertEquals(0, store.staleRejections)
            assertEquals(1, store.commitAttempts)
        }

    @Test
    fun newLiveScopeWithoutStoredCursorReturnsNullCursorAndLiveLease() =
        runTest {
            val lease = TestLease("new-incarnation")
            val store = FakeCursorStore(liveLease = lease)

            val checkpoint = assertNotNull(store.capture(testScope))

            assertEquals(testScope, checkpoint.scope)
            assertNull(checkpoint.cursor)
            assertSame(lease, checkpoint.lease)
        }

    @Test
    fun commitWithStaleLeaseAfterScopeRecreationIsRejectedAndDoesNotAdvance() =
        runTest {
            val firstLease = TestLease("inc-1")
            val store = FakeCursorStore(liveLease = firstLease, initialCursor = SyncCursor("c0"))
            val oldCheckpoint = store.capture(testScope)!!

            val recreatedLease = TestLease("inc-2")
            store.liveLease = recreatedLease

            var staleThrown = false
            try {
                store.commit(oldCheckpoint, SyncCursor("c1"))
            } catch (expected: StaleLeaseException) {
                staleThrown = true
            }
            assertTrue(staleThrown, "commit with an old incarnation lease must be rejected")

            assertEquals(SyncCursor("c0"), store.committed)
            assertEquals(1, store.staleRejections)
            assertEquals(1, store.commitAttempts)

            val newCheckpoint = store.capture(testScope)!!
            assertEquals(recreatedLease, newCheckpoint.lease)
            store.commit(newCheckpoint, SyncCursor("c2"))
            assertEquals(SyncCursor("c2"), store.committed)
        }

    @Test
    fun deletedScopeWithoutLiveLeaseReturnsNoCheckpoint() =
        runTest {
            val store = FakeCursorStore(liveLease = null)
            assertNull(store.capture(testScope))
        }

    @Test
    fun applierReturnsScopeGoneForStaleLeaseAfterRecreation() =
        runTest {
            val firstLease = TestLease("inc-1")
            val applier = RecordingApplier(liveLease = firstLease)
            val event = testEvent()

            val applied = applier.apply(testScope, firstLease, event)
            assertEquals(ApplyOutcome.Applied, applied)

            val recreatedLease = TestLease("inc-2")
            applier.liveLease = recreatedLease

            val stale = applier.apply(testScope, firstLease, event)
            assertEquals(ApplyOutcome.ScopeGone, stale)
            assertSame(firstLease, applier.lastLease)
            assertEquals(2, applier.applyCalls.size)
        }

    @Test
    fun diagnosticEventValidatesCorrelationDurationAndReasonCode() {
        val event =
            SyncDiagnosticEvent(
                cycleId = "cycle-1",
                operationId = "op-1",
                stage = SyncDiagnosticStage.CYCLE,
                outcome = SyncDiagnosticOutcome.SUCCEEDED,
                durationNanos = 5L,
                reasonCode = "ok",
            )
        assertEquals("cycle-1", event.cycleId)
        assertEquals("op-1", event.operationId)
        assertEquals(SyncDiagnosticStage.CYCLE, event.stage)
        assertEquals(SyncDiagnosticOutcome.SUCCEEDED, event.outcome)
        assertEquals(5L, event.durationNanos)
        assertEquals("ok", event.reasonCode)

        val minimal =
            SyncDiagnosticEvent(
                cycleId = null,
                operationId = null,
                stage = SyncDiagnosticStage.SCOPE,
                outcome = SyncDiagnosticOutcome.SKIPPED,
            )
        assertNull(minimal.cycleId)
        assertNull(minimal.operationId)
        assertNull(minimal.durationNanos)
        assertNull(minimal.reasonCode)

        assertFailsWith<IllegalArgumentException> {
            SyncDiagnosticEvent(" ", null, SyncDiagnosticStage.PUSH, SyncDiagnosticOutcome.FAILED)
        }
        assertFailsWith<IllegalArgumentException> {
            SyncDiagnosticEvent(null, " ", SyncDiagnosticStage.PUSH, SyncDiagnosticOutcome.FAILED)
        }
        assertFailsWith<IllegalArgumentException> {
            SyncDiagnosticEvent(
                null,
                null,
                SyncDiagnosticStage.PUSH,
                SyncDiagnosticOutcome.FAILED,
                durationNanos = -1L,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            SyncDiagnosticEvent(
                null,
                null,
                SyncDiagnosticStage.PUSH,
                SyncDiagnosticOutcome.FAILED,
                reasonCode = " ",
            )
        }
    }

    @Test
    fun unsafeApplyOutcomesAreDistinctAndCarryReasonCodes() {
        val retryable = ApplyOutcome.RetryableFailure("busy")
        val corrupt = ApplyOutcome.Corrupt("undecodable")
        val unsupported = ApplyOutcome.Unsupported("unknown-type")

        assertEquals("busy", retryable.reasonCode)
        assertEquals("undecodable", corrupt.reasonCode)
        assertEquals("unknown-type", unsupported.reasonCode)

        val safe: Set<ApplyOutcome> =
            setOf(
                ApplyOutcome.Applied,
                ApplyOutcome.Skipped,
                ApplyOutcome.Superseded,
            )
        assertTrue(ApplyOutcome.Applied in safe)
        assertTrue(ApplyOutcome.ScopeGone !in safe)
        assertTrue(retryable !in safe)
        assertTrue(corrupt !in safe)
        assertTrue(unsupported !in safe)
    }
}
