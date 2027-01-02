package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.HlcTimestamp
import io.github.gazon1.syncengine.contract.PatchOperation
import io.github.gazon1.syncengine.contract.SyncValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class HlcEngineTest {
    @Test
    fun concurrentFirstUseLoadsPersistedStateExactlyOnce() =
        runTest {
            val store = ControlledHlcStore()
            val loadGate = CompletableDeferred<Unit>()
            store.loadGate = loadGate
            val engine = HlcEngine("n1", store, MutableWallClock(1_000L))

            val first = async { engine.tick() }
            val second = async { engine.tock(HlcTimestamp(2_000L, 3L, "remote")) }
            runCurrent()
            assertEquals(1, store.loadCount)

            loadGate.complete(Unit)
            val values = listOf(first.await(), second.await())

            assertEquals(1, store.loadCount)
            assertTrue(values[1].physicalTimeMillis >= values[0].physicalTimeMillis)
            assertEquals(
                values.maxWith(
                    compareBy<HlcTimestamp> {
                        it.physicalTimeMillis
                    }.thenBy { it.logicalCounter },
                ),
                store.timestamps["n1"],
            )
        }

    @Test
    fun tickResetsCounterWhenWallAdvancesAndIncrementsWithinSameMillis() =
        runTest {
            val wall = MutableWallClock(1000L)
            val engine = HlcEngine("n1", InMemoryHlcStore(), wall)

            val first = engine.tick()
            wall.nowMillis = 1000L
            val second = engine.tick()
            wall.nowMillis = 2000L
            val third = engine.tick()

            assertEquals(HlcTimestamp(1000L, 0L, "n1"), first)
            assertEquals(HlcTimestamp(1000L, 1L, "n1"), second)
            assertEquals(HlcTimestamp(2000L, 0L, "n1"), third)
        }

    @Test
    fun tockMergesRemotePhysicalTimeAndCounter() =
        runTest {
            val wall = MutableWallClock(150L)
            val engine = HlcEngine("n1", InMemoryHlcStore(), wall)
            engine.tick()

            val merged = engine.tock(HlcTimestamp(200L, 5L, "remote"))

            assertEquals(200L, merged.physicalTimeMillis)
            assertEquals(6L, merged.logicalCounter)
            assertEquals("n1", merged.nodeId)
        }

    @Test
    fun tockEqualPhysicalTakesMaxCounterPlusOne() =
        runTest {
            val wall = MutableWallClock(150L)
            val engine = HlcEngine("n1", InMemoryHlcStore(), wall)
            engine.tick() // local phys 150, counter 0

            val merged = engine.tock(HlcTimestamp(150L, 7L, "remote"))

            assertEquals(150L, merged.physicalTimeMillis)
            assertEquals(8L, merged.logicalCounter)
        }

    @Test
    fun tockRemoteBehindIncrementsLocalCounter() =
        runTest {
            val wall = MutableWallClock(200L)
            val engine = HlcEngine("n1", InMemoryHlcStore(), wall)
            repeat(6) { engine.tick() } // local phys 200, counter 5

            val merged = engine.tock(HlcTimestamp(100L, 0L, "remote"))

            assertEquals(200L, merged.physicalTimeMillis)
            assertEquals(6L, merged.logicalCounter)
        }

    @Test
    fun persistedStateReloadsAndContinuesMonotonicallyAcrossRestart() =
        runTest {
            val store = InMemoryHlcStore()
            val wall = MutableWallClock(1000L)
            val first = HlcEngine("n1", store, wall)
            first.tick()
            wall.nowMillis = 1000L
            first.tick()
            val saved = store.timestamps["n1"]!!

            val restarted = HlcEngine("n1", store, MutableWallClock(1000L))
            val loaded = restarted.current()
            assertEquals(saved, loaded)

            val next = restarted.tick()
            assertEquals(1000L, next.physicalTimeMillis)
            assertEquals(saved.logicalCounter + 1L, next.logicalCounter)
            assertTrue(store.saveCount >= 3)
        }

    @Test
    fun persistedTimestampsUseWallClockNotMonotonic() =
        runTest {
            val wall = MutableWallClock(1_000L, jumpsPerCall = 3_600_000L)
            val mono = MutableMonotonicClock(0L, stepPerCall = 50L)
            val store = InMemoryHlcStore()
            val engine = HlcEngine("n1", store, wall, mono)

            val first = engine.tick()
            assertEquals(1_000L, first.physicalTimeMillis)

            // The wall clock jumps by an hour between reads; the next tick follows wall time.
            val second = engine.tick()
            assertTrue(second.physicalTimeMillis >= 3_601_000L, "was ${second.physicalTimeMillis}")
            assertEquals(second, store.timestamps["n1"])

            // Monotonic elapsed is measured independently in nanos, unaffected by wall jumps.
            val start = mono.nowNanos()
            val elapsed = engine.elapsedNanos(start)
            assertTrue(elapsed != null && elapsed < 1_000_000L, "elapsed=$elapsed")
        }

    @Test
    fun concurrentSavesSerializeSoOlderTimestampNeverOverwritesNewer() =
        runTest {
            val store = ControlledHlcStore()
            val wall = MutableWallClock(1_000L)
            val gate = CompletableDeferred<Unit>()
            val firstTimestamp = HlcTimestamp(1_000L, 0L, "n1")
            store.gate = firstTimestamp to gate
            val engine = HlcEngine("n1", store, wall)

            val first = async { engine.tick() }
            runCurrent()
            assertEquals(listOf(firstTimestamp), store.saveAttempts)

            wall.nowMillis = 2_000L
            val second = async { engine.tick() }
            runCurrent()

            gate.complete(Unit)
            val firstResult = first.await()
            val secondResult = second.await()

            assertEquals(firstTimestamp, firstResult)
            assertEquals(HlcTimestamp(2_000L, 0L, "n1"), secondResult)
            assertEquals(listOf(firstTimestamp, secondResult), store.saveCompletions)
            assertEquals(secondResult, store.timestamps["n1"])
        }

    @Test
    fun concurrentTickAndTockPersistInMonotonicOrderAcrossSuspendedSave() =
        runTest {
            val store = ControlledHlcStore()
            val wall = MutableWallClock(1_000L)
            val gate = CompletableDeferred<Unit>()
            val older = HlcTimestamp(1_000L, 0L, "n1")
            store.gate = older to gate
            val engine = HlcEngine("n1", store, wall)

            val tick = async { engine.tick() }
            runCurrent()
            val tock = async { engine.tock(HlcTimestamp(5_000L, 7L, "remote")) }
            runCurrent()
            assertEquals(listOf(older), store.saveAttempts)

            gate.complete(Unit)
            val tickValue = tick.await()
            val tockValue = tock.await()

            assertTrue(tockValue.physicalTimeMillis > tickValue.physicalTimeMillis)
            assertEquals(listOf(tickValue, tockValue), store.saveCompletions)
            assertEquals(tockValue, store.timestamps["n1"])
        }

    @Test
    fun cancellationDuringPersistenceReleasesSaveOrderForNextTimestamp() =
        runTest {
            val store = ControlledHlcStore()
            val gate = CompletableDeferred<Unit>()
            val older = HlcTimestamp(1_000L, 0L, "n1")
            store.gate = older to gate
            val engine = HlcEngine("n1", store, MutableWallClock(1_000L))

            val cancelled = async { engine.tick() }
            runCurrent()
            cancelled.cancelAndJoin()

            val next = engine.tick()

            assertEquals(HlcTimestamp(1_000L, 1L, "n1"), next)
            assertEquals(listOf(older, next), store.saveAttempts)
            assertEquals(listOf(next), store.saveCompletions)
            assertEquals(next, store.timestamps["n1"])
        }

    @Test
    fun newerSaveFailureDoesNotAllowOlderTimestampToOverwritePersistedState() =
        runTest {
            val store = ControlledHlcStore()
            val gate = CompletableDeferred<Unit>()
            val older = HlcTimestamp(1_000L, 0L, "n1")
            store.gate = older to gate
            val engine = HlcEngine("n1", store, MutableWallClock(1_000L))

            val first = async { engine.tick() }
            runCurrent()
            val newer =
                async {
                    try {
                        engine.tick()
                        null
                    } catch (failure: IllegalStateException) {
                        failure
                    }
                }
            runCurrent()
            val newerValue = HlcTimestamp(1_000L, 1L, "n1")
            store.failuresByTimestamp[newerValue] = IllegalStateException("newer save failed")

            gate.complete(Unit)
            assertEquals(older, first.await())
            assertTrue(newer.await() is IllegalStateException)
            assertEquals(older, store.timestamps["n1"])

            store.failuresByTimestamp.clear()
            val retried = engine.tick()
            assertEquals(HlcTimestamp(1_000L, 2L, "n1"), retried)
            assertEquals(retried, store.timestamps["n1"])
        }

    @Test
    fun failedSaveDoesNotCountAsPersistedAndNextTickPersists() =
        runTest {
            val store = ControlledHlcStore()
            val wall = MutableWallClock(1_000L)
            val engine = HlcEngine("n1", store, wall)

            store.failure = IllegalStateException("disk full")
            assertFailsWith<IllegalStateException> { engine.tick() }
            assertTrue(store.timestamps.isEmpty())
            assertEquals(1, store.saveAttempts.size)
            assertTrue(store.saveCompletions.isEmpty())

            store.failure = null
            val next = engine.tick()

            assertEquals(HlcTimestamp(1_000L, 1L, "n1"), next)
            assertEquals(next, store.timestamps["n1"])
            assertEquals(2, store.saveAttempts.size)
            assertEquals(listOf(next), store.saveCompletions)

            val restarted = HlcEngine("n1", store, MutableWallClock(1_000L))
            val continued = restarted.tick()
            assertEquals(HlcTimestamp(1_000L, 2L, "n1"), continued)
            assertEquals(continued, store.timestamps["n1"])
        }
}

class SyncPatchBuilderTest {
    @Test
    fun diffProducesSetForChangedAndAddedAndUnsetForRemoved() {
        val current =
            mapOf(
                "a" to SyncValue.Number("1"),
                "b" to SyncValue.Number("2"),
                "c" to SyncValue.Null,
            )
        val confirmed =
            mapOf(
                "a" to SyncValue.Number("1"),
                "b" to SyncValue.Number("9"),
                "d" to SyncValue.Text("gone"),
            )

        val ops = SyncPatchBuilder.diffOperations(current, confirmed)

        val fields = ops.map { it.field }
        assertTrue("b" in fields)
        assertTrue("c" in fields)
        assertTrue("d" in fields)
        assertTrue("a" !in fields)

        val b = ops.first { it.field == "b" }
        assertTrue(b is PatchOperation.Set)
        assertEquals(SyncValue.Number("2"), (b as PatchOperation.Set).value)

        val c = ops.first { it.field == "c" }
        assertTrue(c is PatchOperation.Set)
        assertEquals(SyncValue.Null, (c as PatchOperation.Set).value)

        val d = ops.first { it.field == "d" }
        assertTrue(d is PatchOperation.Unset)
    }

    @Test
    fun explicitNullIsSetNotUnsetAndMissingFieldIsNoOperation() {
        val explicitNull =
            SyncPatchBuilder.diffOperations(
                current = mapOf("x" to SyncValue.Null),
                confirmed = emptyMap(),
            )
        assertEquals(1, explicitNull.size)
        assertTrue(explicitNull.single() is PatchOperation.Set)

        val unchanged =
            SyncPatchBuilder.diffOperations(
                current = mapOf("x" to SyncValue.Text("a")),
                confirmed = mapOf("x" to SyncValue.Text("a")),
            )
        assertTrue(unchanged.isEmpty())
    }

    @Test
    fun coalesceSupersedesEarlierOperationsForTheSameFieldPreservingOrder() {
        val existing =
            listOf(
                PatchOperation.Set("a", SyncValue.Number("1")),
                PatchOperation.Set("b", SyncValue.Number("2")),
            )
        val incoming =
            listOf(
                PatchOperation.Set("a", SyncValue.Number("3")),
                PatchOperation.Unset("c"),
            )

        val merged = SyncPatchBuilder.coalesceOperations(existing, incoming)

        assertEquals(listOf("a", "b", "c"), merged.map { it.field })
        val a = merged.first { it.field == "a" } as PatchOperation.Set
        assertEquals(SyncValue.Number("3"), a.value)
        assertTrue(merged.first { it.field == "c" } is PatchOperation.Unset)
    }

    @Test
    fun coalescePreservesConsecutiveAppendOperationsInOrder() {
        val existing = listOf(PatchOperation.Append("tags", listOf(SyncValue.Text("A"))))
        val incoming = listOf(PatchOperation.Append("tags", listOf(SyncValue.Text("B"))))

        val merged = SyncPatchBuilder.coalesceOperations(existing, incoming)

        assertEquals(existing + incoming, merged)
    }

    @Test
    fun coalescePreservesConsecutiveRemoveOperationsInOrder() {
        val existing = listOf(PatchOperation.Remove("tags", listOf(SyncValue.Text("A"))))
        val incoming = listOf(PatchOperation.Remove("tags", listOf(SyncValue.Text("B"))))

        val merged = SyncPatchBuilder.coalesceOperations(existing, incoming)

        assertEquals(existing + incoming, merged)
    }

    @Test
    fun coalesceSetThenAppendKeepsBothOperationsInOrder() {
        val set =
            PatchOperation.Set(
                "tags",
                SyncValue.ArrayValue(listOf(SyncValue.Text("base"))),
            )
        val append = PatchOperation.Append("tags", listOf(SyncValue.Text("next")))

        val merged = SyncPatchBuilder.coalesceOperations(listOf(set), listOf(append))

        assertEquals(listOf(set, append), merged)
    }

    @Test
    fun coalesceAppendThenSetDropsSupersededAppend() {
        val append = PatchOperation.Append("tags", listOf(SyncValue.Text("old")))
        val set =
            PatchOperation.Set(
                "tags",
                SyncValue.ArrayValue(listOf(SyncValue.Text("new"))),
            )

        val merged = SyncPatchBuilder.coalesceOperations(listOf(append), listOf(set))

        assertEquals(listOf(set), merged)
    }

    @Test
    fun coalesceUnsetThenAppendKeepsBothOperationsInOrder() {
        val unset = PatchOperation.Unset("tags")
        val append = PatchOperation.Append("tags", listOf(SyncValue.Text("next")))

        val merged = SyncPatchBuilder.coalesceOperations(listOf(unset), listOf(append))

        assertEquals(listOf(unset, append), merged)
    }

    @Test
    fun coalesceAppendThenUnsetDropsSupersededAppend() {
        val append = PatchOperation.Append("tags", listOf(SyncValue.Text("old")))
        val unset = PatchOperation.Unset("tags")

        val merged = SyncPatchBuilder.coalesceOperations(listOf(append), listOf(unset))

        assertEquals(listOf(unset), merged)
    }

    @Test
    fun coalescePreservesPerFieldOrderAndFirstSeenFieldOrder() {
        val existing =
            listOf(
                PatchOperation.Append("tags", listOf(SyncValue.Text("A"))),
                PatchOperation.Set("title", SyncValue.Text("old")),
                PatchOperation.Append("tags", listOf(SyncValue.Text("B"))),
            )
        val incoming =
            listOf(
                PatchOperation.Append("tags", listOf(SyncValue.Text("C"))),
                PatchOperation.Set("title", SyncValue.Text("new")),
            )

        val merged = SyncPatchBuilder.coalesceOperations(existing, incoming)

        val expected =
            listOf(
                PatchOperation.Append("tags", listOf(SyncValue.Text("A"))),
                PatchOperation.Append("tags", listOf(SyncValue.Text("B"))),
                PatchOperation.Append("tags", listOf(SyncValue.Text("C"))),
                PatchOperation.Set("title", SyncValue.Text("new")),
            )
        assertEquals(expected, merged)
    }

    @Test
    fun coalesceFoldsReplacingUnsetOperations() {
        val merged =
            SyncPatchBuilder.coalesceOperations(
                existing = listOf(PatchOperation.Unset("tags")),
                incoming = listOf(PatchOperation.Unset("tags")),
            )

        assertEquals(listOf(PatchOperation.Unset("tags")), merged)
    }

    @Test
    fun sameDocumentIdentityChecksTypeAndId() {
        assertTrue(SyncPatchBuilder.sameDocument("Task", "d1", "Task", "d1"))
        assertNotEquals(
            true,
            SyncPatchBuilder.sameDocument("Task", "d1", "Task", "d2"),
        )
        assertTrue(!SyncPatchBuilder.sameDocument("Task", "d1", "Note", "d1"))
    }
}
