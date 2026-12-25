package sample.local.consumer

import io.github.gazon1.syncengine.contract.HlcTimestamp
import io.github.gazon1.syncengine.contract.PatchOperation
import io.github.gazon1.syncengine.contract.SyncDiagnosticEvent
import io.github.gazon1.syncengine.contract.SyncEvent
import io.github.gazon1.syncengine.contract.SyncEventKind
import io.github.gazon1.syncengine.contract.SyncOutboxRecord
import io.github.gazon1.syncengine.contract.SyncPatch
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncShadowRecord
import io.github.gazon1.syncengine.contract.SyncValue
import io.github.gazon1.syncengine.engine.PullPhase
import io.github.gazon1.syncengine.engine.PullStatus
import io.github.gazon1.syncengine.engine.PushPhase
import io.github.gazon1.syncengine.engine.PushSummary
import io.github.gazon1.syncengine.engine.SyncCycleResult
import io.github.gazon1.syncengine.engine.SyncEngine

/** Everything the scenario observed, so the assertions stay outside the implementation. */
data class ScenarioResult(
    val cycle: SyncCycleResult,
    val push: PushSummary?,
    val pendingOutbox: List<SyncOutboxRecord>,
    val shadow: SyncShadowRecord?,
    /** The confirmed state of the pulled document: it follows the server. */
    val pulledShadow: SyncShadowRecord?,
    val committedCursor: String?,
    val remoteDocument: LocalDocument?,
    val acceptedPatches: List<String>,
    val diagnosticEvents: List<SyncDiagnosticEvent>,
)

/**
 * The deterministic end-to-end scenario of the independent consumer.
 *
 * The consumer owns every port: it stores the local mutation in its own outbox, sends it
 * with its own transport, applies the remote event with its own applier and advances its own
 * cursor. The engine only orchestrates.
 */
object LocalConsumerScenario {
    const val DOCUMENT_TYPE: String = "task"
    const val LOCAL_DOCUMENT_ID: String = "doc-local-1"
    const val REMOTE_DOCUMENT_ID: String = "doc-remote-1"
    const val PATCH_ID: String = "patch-local-1"
    const val OWNER_ID: String = "owner-local"
    const val PROFILE_ID: String = "profile-local"

    suspend fun run(): ScenarioResult {
        val scope = SyncScope(ownerId = OWNER_ID, profileId = PROFILE_ID)
        val session = LocalSession(scope)
        val storage = LocalStorage(session)
        val cursorStore = LocalCursorStore(session)
        val server = LocalServer()
        val transport = LocalTransport(session, server)
        val applier = LocalEventApplier(session)
        val wallClock = LocalWallClock()
        val monotonicClock = LocalMonotonicClock()
        val diagnostics = RecordingDiagnostics()

        // The local mutation: one document change the consumer wants to push.
        val patch =
            SyncPatch(
                patchId = PATCH_ID,
                documentType = DOCUMENT_TYPE,
                documentId = LOCAL_DOCUMENT_ID,
                baseVersion = null,
                operations =
                    listOf(
                        PatchOperation.Set("title", SyncValue.Text("Local change")),
                    ),
                timestamp = HlcTimestamp(1_700_000_000_000L, 0L, "node-local"),
            )
        storage.enqueueWithShadow(
            SyncOutboxRecord(
                scope = scope,
                patch = patch,
                createdAtEpochMillis = 1_700_000_000_000L,
                attempt = 0,
            ),
            SyncShadowRecord(
                scope = scope,
                documentType = DOCUMENT_TYPE,
                documentId = LOCAL_DOCUMENT_ID,
                confirmedVersion = null,
                confirmedFields = emptyMap(),
                inFlightPatchId = null,
            ),
        )

        // The remote state: one event the server has for this scope.
        server.append(
            SyncEvent(
                eventId = "event-remote-1",
                documentType = DOCUMENT_TYPE,
                documentId = REMOTE_DOCUMENT_ID,
                version = 1L,
                kind = SyncEventKind.UPDATED,
                timestamp = HlcTimestamp(1_700_000_000_500L, 0L, "node-remote"),
                payload =
                    SyncValue.ObjectValue(
                        mapOf("title" to SyncValue.Text("Remote change")),
                    ),
            ),
        )

        val engine =
            SyncEngine(
                scopeProvider = LocalScopeProvider(session),
                pushPhase =
                    PushPhase(
                        transport = transport,
                        storage = storage,
                        cursorStore = cursorStore,
                        wallClock = wallClock,
                        diagnostics = diagnostics,
                        monotonicClock = monotonicClock,
                    ),
                pullPhase =
                    PullPhase(
                        transport = transport,
                        cursorStore = cursorStore,
                        applier = applier,
                        storage = storage,
                        wallClock = wallClock,
                        diagnostics = diagnostics,
                        monotonicClock = monotonicClock,
                    ),
                monotonicClock = monotonicClock,
                diagnostics = diagnostics,
            )

        val cycle = engine.requestSync()
        val ran =
            cycle as? SyncCycleResult.Ran
                ?: error("the consumer expected a completed cycle, got " + cycle)
        val pullResult =
            ran.pull
                ?: error("the consumer expected a pull result, got " + ran)
        check(pullResult.status == PullStatus.COMMITTED) {
            "the consumer expected a committed pull, got " + pullResult.status
        }

        return ScenarioResult(
            cycle = cycle,
            push = ran.push,
            pendingOutbox = storage.pendingRecords(),
            shadow = storage.shadowOf(scope, DOCUMENT_TYPE, LOCAL_DOCUMENT_ID),
            pulledShadow = storage.shadowOf(scope, DOCUMENT_TYPE, REMOTE_DOCUMENT_ID),
            committedCursor = cursorStore.cursorOf(scope)?.value,
            remoteDocument = applier.documentOf(REMOTE_DOCUMENT_ID),
            acceptedPatches = server.acceptedPatches.toList(),
            diagnosticEvents = diagnostics.events(),
        )
    }
}
