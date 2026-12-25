package io.github.gazon1.syncengine.contract

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SyncValueTest {
    @Test
    fun explicitNullIsAValueAndDiffersFromMissingKey() {
        val withNull = SyncValue.ObjectValue(mapOf("a" to SyncValue.Null))
        val missing = SyncValue.ObjectValue(emptyMap())

        assertTrue(withNull.fields.containsKey("a"))
        assertEquals(SyncValue.Null, withNull.fields["a"])
        assertEquals(1, withNull.fields.size)

        assertTrue("a" !in missing.fields)
        assertEquals(null, missing.fields["a"])
        assertEquals(0, missing.fields.size)
    }

    @Test
    fun nestedArraysAndObjectsPreserveStructureAndNulls() {
        val value =
            SyncValue.ObjectValue(
                mapOf(
                    "tags" to
                        SyncValue.ArrayValue(
                            listOf(
                                SyncValue.Text("x"),
                                SyncValue.Number("42.5"),
                                SyncValue.BooleanValue(true),
                                SyncValue.Null,
                                SyncValue.ArrayValue(listOf(SyncValue.Number("1"))),
                                SyncValue.ObjectValue(mapOf("k" to SyncValue.Text("v"))),
                            ),
                        ),
                ),
            )

        val tags = (value.fields["tags"] as SyncValue.ArrayValue).values
        assertEquals(6, tags.size)
        assertEquals(SyncValue.Null, tags[3])
        assertEquals(
            SyncValue.ArrayValue(listOf(SyncValue.Number("1"))),
            tags[4],
        )
        assertEquals(
            SyncValue.ObjectValue(mapOf("k" to SyncValue.Text("v"))),
            tags[5],
        )
    }

    @Test
    fun numberPreservesArbitraryPrecisionRawText() {
        val raw = "12345678901234567890.12345678901234567890"
        assertEquals(raw, SyncValue.Number(raw).raw)
        assertEquals("-0.0001E+3", SyncValue.Number("-0.0001E+3").raw)
    }

    @Test
    fun numberAcceptsCanonicalDecimalForms() {
        listOf(
            "0",
            "-0",
            "1",
            "-1",
            "0.0",
            "-0.0",
            "10",
            "123.45",
            "0.0001",
            "1e0",
            "1e10",
            "1E+00",
            "1E+10",
            "1.5e-3",
            "0.1e-0",
            "-0.5",
            "-123456789.000",
        ).forEach { SyncValue.Number(it) }
    }

    @Test
    fun numberRejectsBlankOrNonCanonicalText() {
        listOf(
            "",
            "   ",
            "abc",
            " 1",
            "1 ",
            "01",
            "-01",
            "00",
            "00.1",
            "-00",
            ".5",
            ".5e2",
            "1.",
            "1.e2",
            "+0",
            "+1",
            "-",
            "--1",
            "1.2.3",
            "1e",
            "1E",
            "1e+",
            "1e-",
            "1e2.3",
            "NaN",
            "Infinity",
            "-Infinity",
            "0x10",
            "1_000",
        ).forEach { bad ->
            assertFailsWith<IllegalArgumentException>("expected rejection for: $bad") {
                SyncValue.Number(bad)
            }
        }
    }

    @Test
    fun patchOperationsRemainDistinctTypes() {
        val operations: List<PatchOperation> =
            listOf(
                PatchOperation.Set("f", SyncValue.Text("v")),
                PatchOperation.Unset("f"),
                PatchOperation.Append("f", listOf(SyncValue.Number("1"))),
                PatchOperation.Remove("f", listOf(SyncValue.Text("x"))),
            )

        assertEquals(4, operations.size)
        assertTrue(operations[0] is PatchOperation.Set)
        assertTrue(operations[1] is PatchOperation.Unset)
        assertTrue(operations[2] is PatchOperation.Append)
        assertTrue(operations[3] is PatchOperation.Remove)
        operations.forEach { assertEquals("f", it.field) }

        val nullAndUnset: List<PatchOperation> =
            listOf(
                PatchOperation.Set("f", SyncValue.Null),
                PatchOperation.Unset("f"),
            )
        assertTrue(nullAndUnset[0] is PatchOperation.Set)
        assertEquals(SyncValue.Null, (nullAndUnset[0] as PatchOperation.Set).value)
        assertTrue(nullAndUnset[1] is PatchOperation.Unset)
        assertNotEquals(nullAndUnset[0], nullAndUnset[1])
        assertNotEquals(operations[0], operations[1])
        assertNotEquals(operations[2], operations[3])
    }

    @Test
    fun blankIdentifiersAndNegativeNumbersAreRejected() {
        assertFailsWith<IllegalArgumentException> { SyncScope("", "p") }
        assertFailsWith<IllegalArgumentException> { SyncScope("o", "  ") }
        SyncScope("o", "")

        assertFailsWith<IllegalArgumentException> { SyncIdentity(" ") }
        assertFailsWith<IllegalArgumentException> {
            SyncDocument(" ", "id", emptyMap())
        }
        assertFailsWith<IllegalArgumentException> {
            SyncDocument("Task", "", emptyMap())
        }
        assertFailsWith<IllegalArgumentException> {
            SyncDocument("Task", "id", mapOf(" " to SyncValue.Null))
        }
        assertFailsWith<IllegalArgumentException> { HlcTimestamp(-1, 0, "n") }
        assertFailsWith<IllegalArgumentException> { HlcTimestamp(0, -1, "n") }
        assertFailsWith<IllegalArgumentException> { HlcTimestamp(0, 0, " ") }

        assertFailsWith<IllegalArgumentException> {
            SyncPatch(" ", "Task", "d", null, testOperations, testHlc)
        }
        assertFailsWith<IllegalArgumentException> {
            SyncPatch("p", "Task", "d", -1L, testOperations, testHlc)
        }
        assertFailsWith<IllegalArgumentException> {
            SyncEvent(" ", "Task", "d", 1L, SyncEventKind.UPDATED)
        }
        assertFailsWith<IllegalArgumentException> {
            SyncEvent("e", "Task", "d", -1L, SyncEventKind.UPDATED)
        }
        assertFailsWith<IllegalArgumentException> {
            SyncEvent("e", "Task", "d", 1L, SyncEventKind.UPDATED, protocolVersion = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            SyncEvent("e", "Task", "d", 1L, SyncEventKind.UPDATED, profileId = "  ")
        }
        SyncEvent("e", "Task", "d", 1L, SyncEventKind.UPDATED, profileId = "")
        assertFailsWith<IllegalArgumentException> { SyncCursor(" ") }
        assertFailsWith<IllegalArgumentException> {
            SyncOutboxRecord(testScope, testPatch(), -1L, 0)
        }
        assertFailsWith<IllegalArgumentException> {
            SyncOutboxRecord(testScope, testPatch(), 1L, -1)
        }
        assertFailsWith<IllegalArgumentException> {
            testShadow().copy(inFlightFields = mapOf(" " to SyncValue.Null))
        }
        assertFailsWith<IllegalArgumentException> {
            SyncDeadLetterRecord(
                testScope,
                " ",
                DeadLetterKind.UNREADABLE_INBOUND,
                "r",
                1L,
                "Task",
                "d",
                1,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            SyncDeadLetterRecord(
                testScope,
                "op",
                DeadLetterKind.UNREADABLE_INBOUND,
                " ",
                1L,
                "Task",
                "d",
                1,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            SyncDeadLetterRecord(
                testScope,
                "op",
                DeadLetterKind.UNREADABLE_INBOUND,
                "r",
                1L,
                " ",
                "d",
                1,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            SyncDeadLetterRecord(
                testScope,
                "op",
                DeadLetterKind.UNREADABLE_INBOUND,
                "r",
                1L,
                "Task",
                " ",
                1,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            SyncDeadLetterRecord(
                testScope,
                "op",
                DeadLetterKind.UNREADABLE_INBOUND,
                "r",
                1L,
                "Task",
                "d",
                0,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            SyncDeadLetterRecord(
                testScope,
                "op",
                DeadLetterKind.UNREADABLE_INBOUND,
                "r",
                1L,
                "Task",
                "d",
                1,
                documentVersion = -1L,
            )
        }
    }

    @Test
    fun emptyProfileIsAllowedButBlankOwnerIsNot() {
        val account = SyncScope("owner-1", "")
        assertEquals("", account.profileId)
        assertNotEquals(account, SyncScope("owner-1", "profile-1"))
    }
}
