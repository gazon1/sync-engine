package io.github.gazon1.syncengine.contract

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

class ContractSerializationTest {
    private val json: Json =
        Json {
            encodeDefaults = true
            ignoreUnknownKeys = false
        }

    private inline fun <reified T> roundTrip(value: T) {
        val encoded = json.encodeToString<T>(value)
        val decoded = json.decodeFromString<T>(encoded)
        assertEquals(value, decoded)
    }

    @Test
    fun syncValueUsesStableShortDiscriminators() {
        assertEquals("""{"type":"null"}""", json.encodeToString<SyncValue>(SyncValue.Null))
        assertEquals(
            """{"type":"text","value":"hi"}""",
            json.encodeToString<SyncValue>(SyncValue.Text("hi")),
        )
        assertEquals(
            """{"type":"boolean","value":true}""",
            json.encodeToString<SyncValue>(SyncValue.BooleanValue(true)),
        )
        assertEquals(
            """{"type":"number","raw":"1.50"}""",
            json.encodeToString<SyncValue>(SyncValue.Number("1.50")),
        )
        assertEquals(
            """{"type":"array","values":[]}""",
            json.encodeToString<SyncValue>(SyncValue.ArrayValue(emptyList())),
        )
        assertEquals(
            """{"type":"object","fields":{}}""",
            json.encodeToString<SyncValue>(SyncValue.ObjectValue(emptyMap())),
        )
    }

    @Test
    fun syncValueAlgebraRoundTripsRecursively() {
        val values =
            listOf(
                SyncValue.Null,
                SyncValue.Text("hello"),
                SyncValue.BooleanValue(false),
                SyncValue.Number("12345678901234567890.123456789"),
                SyncValue.ArrayValue(
                    listOf(
                        SyncValue.Null,
                        SyncValue.Number("1"),
                        SyncValue.ObjectValue(mapOf("k" to SyncValue.Text("v"))),
                    ),
                ),
                SyncValue.ObjectValue(
                    mapOf(
                        "a" to SyncValue.Text("b"),
                        "n" to SyncValue.Number("-3.5"),
                        "arr" to SyncValue.ArrayValue(listOf(SyncValue.BooleanValue(true))),
                    ),
                ),
            )
        values.forEach { roundTrip<SyncValue>(it) }
    }

    @Test
    fun patchOperationsUseStableDiscriminatorsAndRoundTrip() {
        assertEquals(
            """{"type":"Set","field":"f","value":{"type":"null"}}""",
            json.encodeToString<PatchOperation>(PatchOperation.Set("f", SyncValue.Null)),
        )
        assertEquals(
            """{"type":"Unset","field":"f"}""",
            json.encodeToString<PatchOperation>(PatchOperation.Unset("f")),
        )
        assertEquals(
            """{"type":"Append","field":"f","values":[{"type":"number","raw":"1"}]}""",
            json.encodeToString<PatchOperation>(
                PatchOperation.Append("f", listOf(SyncValue.Number("1"))),
            ),
        )
        assertEquals(
            """{"type":"Remove","field":"f","values":[{"type":"text","value":"x"}]}""",
            json.encodeToString<PatchOperation>(
                PatchOperation.Remove("f", listOf(SyncValue.Text("x"))),
            ),
        )

        val ops =
            listOf(
                PatchOperation.Set("f", SyncValue.Text("v")),
                PatchOperation.Unset("g"),
                PatchOperation.Append("h", listOf(SyncValue.Number("1"), SyncValue.Null)),
                PatchOperation.Remove("i", listOf(SyncValue.BooleanValue(false))),
            )
        ops.forEach { roundTrip<PatchOperation>(it) }
    }

    @Test
    fun pushOutcomesUseStableDiscriminatorsAndRoundTrip() {
        assertEquals(
            """{"type":"Accepted","patchId":"p1","serverVersion":5}""",
            json.encodeToString<PushOutcome>(PushOutcome.Accepted("p1", 5L)),
        )
        assertEquals(
            """{"type":"Conflict","patchId":"p2","serverVersion":4}""",
            json.encodeToString<PushOutcome>(PushOutcome.Conflict("p2", 4L)),
        )
        assertEquals(
            """{"type":"TerminalRejected","patchId":"p3","reasonCode":"invalid"}""",
            json.encodeToString<PushOutcome>(PushOutcome.TerminalRejected("p3", "invalid")),
        )
        assertEquals(
            """{"type":"RetryableFailure","patchId":"p4","reasonCode":"busy"}""",
            json.encodeToString<PushOutcome>(PushOutcome.RetryableFailure("p4", "busy")),
        )
        assertEquals(
            """{"type":"DeliveryUnknown","patchId":"p5","reasonCode":"timeout"}""",
            json.encodeToString<PushOutcome>(PushOutcome.DeliveryUnknown("p5", "timeout")),
        )

        val outcomes =
            listOf(
                PushOutcome.Accepted("p1", null),
                PushOutcome.Conflict("p2", 4L),
                PushOutcome.TerminalRejected("p3", "invalid"),
                PushOutcome.RetryableFailure("p4", "busy"),
                PushOutcome.DeliveryUnknown("p5", "unknown"),
            )
        outcomes.forEach { roundTrip<PushOutcome>(it) }
    }

    @Test
    fun deadLetterKindEnumNamesAreStable() {
        DeadLetterKind.entries.forEach { kind ->
            assertEquals("\"${kind.name}\"", json.encodeToString<DeadLetterKind>(kind))
            assertEquals(kind, json.decodeFromString<DeadLetterKind>("\"${kind.name}\""))
        }
        assertEquals(
            "\"RETRY_BUDGET_EXHAUSTED\"",
            json.encodeToString(DeadLetterKind.RETRY_BUDGET_EXHAUSTED),
        )
        assertEquals(
            "\"TERMINAL_OUTBOUND_REJECTION\"",
            json.encodeToString(DeadLetterKind.TERMINAL_OUTBOUND_REJECTION),
        )
        assertEquals(
            "\"UNREADABLE_INBOUND\"",
            json.encodeToString(DeadLetterKind.UNREADABLE_INBOUND),
        )
    }

    @Test
    fun syncEventKindEnumNamesAreStable() {
        SyncEventKind.entries.forEach { kind ->
            assertEquals("\"${kind.name}\"", json.encodeToString<SyncEventKind>(kind))
            assertEquals(kind, json.decodeFromString<SyncEventKind>("\"${kind.name}\""))
        }
        assertEquals(
            "\"DELETED\"",
            json.encodeToString(SyncEventKind.DELETED),
        )
        assertEquals(
            "\"UNKNOWN\"",
            json.encodeToString(SyncEventKind.UNKNOWN),
        )
    }

    @Test
    fun syncEventCarriesAdapterMetadataAndUnreadablePayloadLosslessly() {
        val event =
            testEvent(
                kind = SyncEventKind.DELETED,
                timestamp = null,
                payload = SyncValue.Text("not a document"),
                protocolVersion = 2,
                profileId = "profile-1",
            )
        roundTrip<SyncEvent>(event)
        assertEquals(SyncEventKind.DELETED, event.kind)
        assertEquals(null, event.timestamp)
        assertEquals(SyncValue.Text("not a document"), event.payload)
        assertEquals(2, event.protocolVersion)
        assertEquals("profile-1", event.profileId)

        val unknown = testEvent(kind = SyncEventKind.UNKNOWN, payload = null)
        roundTrip<SyncEvent>(unknown)
        assertEquals(SyncEventKind.UNKNOWN, unknown.kind)
        assertEquals(null, unknown.payload)
    }

    @Test
    fun allRecordsAndMessagesRoundTrip() {
        val patch = testPatch()
        val event = testEvent()
        roundTrip<SyncScope>(testScope)
        roundTrip<SyncIdentity>(SyncIdentity("node-1"))
        roundTrip<HlcTimestamp>(testHlc)
        roundTrip<SyncCursor>(SyncCursor("cursor-1"))
        roundTrip<SyncPatch>(patch)
        roundTrip<SyncScopedPatch>(SyncScopedPatch(scope = testScope, patch = patch))
        roundTrip<SyncEvent>(event)
        roundTrip<PullPage>(PullPage(listOf(event), SyncCursor("next"), true))
        roundTrip<SyncOutboxRecord>(testOutbox(patch = patch))
        roundTrip<SyncShadowRecord>(testShadow())
        roundTrip<SyncShadowRecord>(
            testShadow().copy(
                inFlightPatchId = patch.patchId,
                inFlightFields = mapOf("title" to SyncValue.Text("pending")),
            ),
        )
        roundTrip<SyncDeadLetterRecord>(
            SyncDeadLetterRecord(
                scope = testScope,
                operationId = "op-1",
                kind = DeadLetterKind.UNREADABLE_INBOUND,
                reasonCode = "corrupt-event",
                createdAtEpochMillis = 1_700_000_000_000L,
                documentType = "Task",
                documentId = "t1",
                attempts = 1,
                payload = SyncValue.ObjectValue(mapOf("title" to SyncValue.Text("unreadable"))),
                documentVersion = 42L,
            ),
        )
        roundTrip<PushBatchResult>(
            PushBatchResult(listOf(PushOutcome.Accepted("p1", 1L))),
        )
        roundTrip<SyncDocument>(
            SyncDocument("Task", "t1", mapOf("title" to SyncValue.Text("x"))),
        )
        roundTrip<DocumentDescriptor>(
            DocumentDescriptor("Task", setOf("title", "done"), setOf("title")),
        )
    }
}
