package io.github.gazon1.syncengine.contract

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame

class ScopeLeaseTest {
    @Test
    fun scopeEqualityIsByOwnerAndProfile() {
        assertEquals(SyncScope("o", "p"), SyncScope("o", "p"))
        assertNotEquals(SyncScope("o", "p"), SyncScope("o", "other"))
        assertNotEquals(SyncScope("o1", "p"), SyncScope("o2", "p"))
    }

    @Test
    fun emptyProfileAccountScopeIsDistinctFromNamedProfile() {
        val account = SyncScope("o", "")
        val named = SyncScope("o", "p")
        assertEquals("", account.profileId)
        assertNotEquals(account, named)
    }

    @Test
    fun identityEqualityIsByNodeId() {
        assertEquals(SyncIdentity("node-1"), SyncIdentity("node-1"))
        assertNotEquals(SyncIdentity("node-1"), SyncIdentity("node-2"))
    }

    @Test
    fun recordsWithSameDocumentIdInDifferentScopesAreNotEqual() {
        val inFirstScope = testShadow(scope = testScope)
        val inOtherScope = testShadow(scope = otherScope)

        assertEquals(inFirstScope.documentId, inOtherScope.documentId)
        assertNotEquals(inFirstScope.scope, inOtherScope.scope)
        assertNotEquals(inFirstScope, inOtherScope)
    }

    @Test
    fun leaseIsCarriedByIdentityThroughCheckpointApplyAndCommit() =
        runTest {
            val lease = TestLease("incarnation-1")
            val checkpoint = CursorCheckpoint(testScope, SyncCursor("c1"), lease)
            assertSame(lease, checkpoint.lease)

            val applier = RecordingApplier(liveLease = lease)
            val event = testEvent()
            applier.apply(testScope, lease, event)
            assertSame(lease, applier.lastLease)
            assertSame(testScope, applier.lastScope)
            assertEquals(1, applier.applyCalls.size)
            assertSame(event, applier.applyCalls.single().event)

            val store = FakeCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val captured = store.capture(testScope)!!
            assertSame(lease, captured.lease)
            store.commit(captured, SyncCursor("c1"))
            assertEquals(SyncCursor("c1"), store.committed)
        }

    @Test
    fun distinctLeaseIncarnationsAreNotEqual() {
        val first = TestLease("incarnation-1")
        val second = TestLease("incarnation-2")
        assertEquals(first, first)
        assertNotEquals<SyncScopeLease>(first, second)
    }

    @Test
    fun repeatedRepresentationsOfSameLeaseIncarnationAreValueEqual() =
        runTest {
            val first = TestLease("incarnation-1")
            val second = TestLease("incarnation-1")
            assertNotSame(first, second)
            assertEquals<SyncScopeLease>(first, second)

            val store =
                FakeCursorStore(liveLease = first, initialCursor = SyncCursor("c0"))
            val checkpoint = store.capture(testScope)!!
            store.liveLease = second
            store.commit(checkpoint, SyncCursor("c1"))
            assertEquals(SyncCursor("c1"), store.committed)

            val applier = RecordingApplier(liveLease = second)
            assertEquals(ApplyOutcome.Applied, applier.apply(testScope, first, testEvent()))
        }
}
