package sample.local.consumer

import io.github.gazon1.syncengine.contract.SyncDiagnosticOutcome
import io.github.gazon1.syncengine.contract.SyncDiagnosticStage
import io.github.gazon1.syncengine.contract.SyncScope
import io.github.gazon1.syncengine.contract.SyncValue
import io.github.gazon1.syncengine.engine.SyncCycleResult
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The end-to-end proof of the independent consumer.
 *
 * The consumer implements the ports of the published artifacts by itself and runs one
 * deterministic scenario: a local mutation is pushed, a remote event is applied and the
 * cursor is committed. Nothing of SingularityApp is involved.
 */
class LocalConsumerScenarioTest {
    @Test
    fun cursorCaptureSeparatesNewLiveScopeFromDeletedScope() =
        runTest {
            val scope = SyncScope("owner-local", "profile-local")
            val session = LocalSession(scope)
            val cursorStore = LocalCursorStore(session)

            val initial = assertNotNull(cursorStore.capture(scope))
            assertNull(initial.cursor)

            session.delete()
            assertNull(cursorStore.capture(scope))
        }

    @Test
    fun localMutationIsPushedAndRemoteEventIsApplied() =
        runTest {
            val result = LocalConsumerScenario.run()

            val ran = assertNotNull(result.cycle as? SyncCycleResult.Ran)

            // The push: the claimed record was delivered and settled.
            val push = assertNotNull(result.push)
            assertEquals(1, push.processed)
            assertEquals(1, push.accepted)
            assertEquals(0, push.retried)
            assertEquals(0, push.deadLettered)
            assertEquals(listOf(LocalConsumerScenario.PATCH_ID), result.acceptedPatches)
            assertTrue(result.pendingOutbox.isEmpty())

            // The settlement promoted the shadow to the confirmed state of the server.
            val shadow = assertNotNull(result.shadow)
            assertEquals(1L, shadow.confirmedVersion)
            assertNull(shadow.inFlightPatchId)
            assertEquals(SyncValue.Text("Local change"), shadow.confirmedFields["title"])

            // The pull: the remote event was applied by the consumer's own applier and the
            // consumer's own cursor advanced.
            assertEquals("1", result.committedCursor)
            val document = assertNotNull(result.remoteDocument)
            assertEquals(1L, document.version)
            assertEquals(SyncValue.Text("Remote change"), document.fields["title"])

            // The confirmed state of the pulled document follows the server: the
            // consumer's own storage inserted the shadow of a document this device
            // never pushed.
            val pulledShadow = assertNotNull(result.pulledShadow)
            assertEquals(1L, pulledShadow.confirmedVersion)
            assertEquals(SyncValue.Text("Remote change"), pulledShadow.confirmedFields["title"])
        }

    @Test
    fun diagnosticsDescribeTheCycleWithoutSensitiveValues() =
        runTest {
            val result = LocalConsumerScenario.run()

            val stages =
                result.diagnosticEvents
                    .map { event ->
                        event.stage to event.outcome
                    }.toSet()
            assertTrue(
                (SyncDiagnosticStage.CYCLE to SyncDiagnosticOutcome.SUCCEEDED) in stages,
                "the cycle completion event is missing: $stages",
            )
            assertTrue(
                (SyncDiagnosticStage.PUSH to SyncDiagnosticOutcome.SUCCEEDED) in stages,
                "the push completion event is missing: $stages",
            )
            assertTrue(
                (SyncDiagnosticStage.APPLY to SyncDiagnosticOutcome.SUCCEEDED) in stages,
                "the apply event is missing: $stages",
            )
            assertTrue(
                (SyncDiagnosticStage.COMMIT to SyncDiagnosticOutcome.SUCCEEDED) in stages,
                "the commit event is missing: $stages",
            )

            // Redaction: no owner, profile, document or payload value reaches an event.
            val forbidden =
                listOf(
                    LocalConsumerScenario.OWNER_ID,
                    LocalConsumerScenario.PROFILE_ID,
                    LocalConsumerScenario.LOCAL_DOCUMENT_ID,
                    LocalConsumerScenario.REMOTE_DOCUMENT_ID,
                    "Local change",
                    "Remote change",
                )
            result.diagnosticEvents.forEach { event ->
                val text = event.toString()
                forbidden.forEach { secret ->
                    assertTrue(
                        !text.contains(secret),
                        "the diagnostics event leaks a sensitive value: $text",
                    )
                }
            }
        }
}
