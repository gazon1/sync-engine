package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.HlcStore
import io.github.gazon1.syncengine.contract.HlcTimestamp
import io.github.gazon1.syncengine.contract.MonotonicClock
import io.github.gazon1.syncengine.contract.PatchOperation
import io.github.gazon1.syncengine.contract.SyncCursor
import io.github.gazon1.syncengine.contract.SyncDiagnosticEvent
import io.github.gazon1.syncengine.contract.SyncDiagnostics
import io.github.gazon1.syncengine.contract.SyncEvent
import io.github.gazon1.syncengine.contract.SyncEventKind
import io.github.gazon1.syncengine.contract.SyncOutboxRecord
import io.github.gazon1.syncengine.contract.SyncPatch
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncScopeProvider
import io.github.gazon1.syncengine.contract.SyncShadowRecord
import io.github.gazon1.syncengine.contract.SyncValue
import io.github.gazon1.syncengine.contract.WallClock
import kotlinx.coroutines.CompletableDeferred

internal val testScope: SyncScope = SyncScope("owner-1", "profile-1")
internal val testAccountScope: SyncScope = SyncScope("owner-1", "")
internal val otherScope: SyncScope = SyncScope("owner-2", "profile-2")
internal val otherOwnerAccountScope: SyncScope = SyncScope("owner-2", "")
internal val otherProfileSameOwnerScope: SyncScope = SyncScope("owner-1", "profile-2")
internal val testHlc: HlcTimestamp = HlcTimestamp(1_700_000_000_000L, 0L, "node-1")

internal class TestLease(
    val incarnation: String,
) : io.github.gazon1.syncengine.contract.SyncScopeLease {
    override fun equals(other: Any?): Boolean =
        other is TestLease && other.incarnation == incarnation

    override fun hashCode(): Int = incarnation.hashCode()

    override fun toString(): String = "TestLease($incarnation)"
}

internal class MutableWallClock(
    var nowMillis: Long = 1_700_000_000_000L,
    var jumpsPerCall: Long = 0L,
) : WallClock {
    override fun nowEpochMillis(): Long {
        val current = nowMillis
        nowMillis += jumpsPerCall
        return current
    }
}

internal class MutableMonotonicClock(
    var nowNanosValue: Long = 0L,
    var stepPerCall: Long = 1_000L,
) : MonotonicClock {
    override fun nowNanos(): Long {
        val current = nowNanosValue
        nowNanosValue += stepPerCall
        return current
    }
}

internal class InMemoryHlcStore : HlcStore {
    val timestamps = mutableMapOf<String, HlcTimestamp>()
    var saveCount: Int = 0
        private set

    override suspend fun load(nodeId: String): HlcTimestamp? = timestamps[nodeId]

    override suspend fun save(timestamp: HlcTimestamp) {
        saveCount++
        timestamps[timestamp.nodeId] = timestamp
    }
}

internal class ControlledHlcStore : HlcStore {
    val timestamps = mutableMapOf<String, HlcTimestamp>()
    val saveAttempts = mutableListOf<HlcTimestamp>()
    val saveCompletions = mutableListOf<HlcTimestamp>()
    var loadCount: Int = 0
    var loadGate: CompletableDeferred<Unit>? = null
    var failure: Throwable? = null
    val failuresByTimestamp = mutableMapOf<HlcTimestamp, Throwable>()
    var gate: Pair<HlcTimestamp, CompletableDeferred<Unit>>? = null

    override suspend fun load(nodeId: String): HlcTimestamp? {
        loadCount++
        loadGate?.await()
        return timestamps[nodeId]
    }

    override suspend fun save(timestamp: HlcTimestamp) {
        saveAttempts += timestamp
        val gated = gate
        if (gated != null && gated.first == timestamp) {
            gated.second.await()
        }
        failuresByTimestamp[timestamp]?.let { throw it }
        failure?.let { throw it }
        saveCompletions += timestamp
        timestamps[timestamp.nodeId] = timestamp
    }
}

internal class InMemoryScopeProvider(
    var current: SyncScope? = testScope,
) : SyncScopeProvider {
    override suspend fun currentScope(): SyncScope? = current
}

internal class RecordingDiagnostics : SyncDiagnostics {
    val events = mutableListOf<SyncDiagnosticEvent>()

    override fun record(event: SyncDiagnosticEvent) {
        events += event
    }
}

internal fun testPatch(
    patchId: String = "patch-1",
    documentType: String = "Task",
    documentId: String = "doc-1",
    baseVersion: Long? = 1L,
): SyncPatch =
    SyncPatch(
        patchId = patchId,
        documentType = documentType,
        documentId = documentId,
        baseVersion = baseVersion,
        operations = listOf(PatchOperation.Set("title", SyncValue.Text("value-$patchId"))),
        timestamp = testHlc,
    )

internal fun testEvent(
    eventId: String = "event-1",
    documentType: String = "Task",
    documentId: String = "doc-1",
    version: Long = 2L,
    kind: SyncEventKind = SyncEventKind.UPDATED,
    payload: SyncValue? = SyncValue.ObjectValue(mapOf("title" to SyncValue.Text("remote"))),
    protocolVersion: Int = 1,
    profileId: String = "",
): SyncEvent =
    SyncEvent(
        eventId = eventId,
        documentType = documentType,
        documentId = documentId,
        version = version,
        kind = kind,
        timestamp = testHlc,
        payload = payload,
        protocolVersion = protocolVersion,
        profileId = profileId,
    )

internal fun outboxRecord(
    patchId: String,
    scope: SyncScope = testScope,
    documentType: String = "Task",
    documentId: String = "doc-1",
    attempt: Int = 0,
): SyncOutboxRecord =
    SyncOutboxRecord(
        scope = scope,
        patch = testPatch(patchId, documentType, documentId),
        createdAtEpochMillis = 1_700_000_000_000L,
        attempt = attempt,
    )

internal fun shadowRecord(
    scope: SyncScope = testScope,
    documentType: String = "Task",
    documentId: String = "doc-1",
    confirmedVersion: Long? = 1L,
    inFlightPatchId: String? = null,
    confirmedFields: Map<String, SyncValue> = mapOf("title" to SyncValue.Text("confirmed")),
    inFlightFields: Map<String, SyncValue>? = null,
): SyncShadowRecord =
    SyncShadowRecord(
        scope = scope,
        documentType = documentType,
        documentId = documentId,
        confirmedVersion = confirmedVersion,
        confirmedFields = confirmedFields,
        inFlightPatchId = inFlightPatchId,
        inFlightFields = inFlightFields,
    )

internal fun cursor(value: String): SyncCursor = SyncCursor(value)
