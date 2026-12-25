package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.ApplyOutcome
import io.github.gazon1.syncengine.contract.DeadLetterKind
import io.github.gazon1.syncengine.contract.PullPage
import io.github.gazon1.syncengine.contract.SyncCursor
import io.github.gazon1.syncengine.contract.SyncEventKind
import io.github.gazon1.syncengine.contract.SyncScopeLease
import io.github.gazon1.syncengine.contract.SyncValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PullPhaseTest {
    private val lease1 = TestLease("incarnation-1")
    private val lease2 = TestLease("incarnation-2")

    private fun phase(
        transport: InMemoryTransport,
        store: InMemoryCursorStore,
        applier: InMemoryApplier,
        storage: InMemoryStorage = InMemoryStorage(),
        clock: MutableWallClock = MutableWallClock(),
        maxPages: Int = 100,
    ) = PullPhase(transport, store, applier, storage, clock, maxPages = maxPages)

    private fun page(
        vararg events: io.github.gazon1.syncengine.contract.SyncEvent,
        next: String? = "c1",
        hasMore: Boolean = true,
    ) = PullPage(events.toList(), next?.let { SyncCursor(it) }, hasMore)

    @Test
    fun safeEventsCommitCursorAndHasMoreFetchesFromNewCursor() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)

            val e1 = testEvent("e1")
            val e2 = testEvent("e2")
            transport.pullPages.add(page(e1, next = "c1", hasMore = true))
            transport.pullPages.add(page(e2, next = "c2", hasMore = false))

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.COMMITTED, result.status)
            assertEquals(2, result.received)
            assertEquals(2, result.applied)
            assertEquals(2, result.pages)
            val cursors = transport.pullCalls.map { it.first!!.value to it.second }
            assertEquals(listOf("c0" to 100, "c1" to 100), cursors)
            assertEquals(SyncCursor("c2"), store.committed)
            assertEquals(2, store.commitCount)
            assertTrue(applier.calls.all { it.lease == lease1 })
            assertEquals(listOf("e1", "e2"), applier.calls.map { it.event.eventId })
        }

    @Test
    fun eventKindProtocolProfileAndPayloadReachApplierUnchanged() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            val event =
                testEvent(
                    eventId = "e1",
                    kind = SyncEventKind.UNKNOWN,
                    payload = SyncValue.Text("not a document"),
                    protocolVersion = 2,
                    profileId = "profile-1",
                )
            transport.pullPages.add(page(event, next = "c1", hasMore = false))

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.COMMITTED, result.status)
            assertEquals(event, applier.calls.single().event)
            assertEquals(
                SyncEventKind.UNKNOWN,
                applier.calls
                    .single()
                    .event.kind,
            )
            assertEquals(
                SyncValue.Text("not a document"),
                applier.calls
                    .single()
                    .event.payload,
            )
        }

    @Test
    fun fetchFailureBeforeFirstCommitReturnsFailedAndKeepsCursor() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            transport.pullException = RuntimeException("first fetch failed")

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.FAILED, result.status)
            assertEquals("pull-failure", result.reasonCode)
            assertEquals(0, result.received)
            assertEquals(0, result.applied)
            assertEquals(1, result.pages)
            assertEquals(1, transport.pullCalls.size)
            assertEquals(0, store.commitCount)
            assertEquals(SyncCursor("c0"), store.committed)
            assertTrue(applier.calls.isEmpty())
        }

    @Test
    fun fetchFailureAfterOneCommitReturnsHeldAndKeepsCommittedCursor() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            transport.pullPages.add(page(testEvent("e1"), next = "c1", hasMore = true))
            var fetchCount = 0
            transport.onPull = { _, _ ->
                fetchCount++
                if (fetchCount == 2) {
                    transport.pullException = RuntimeException("second fetch failed")
                }
            }

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.HELD, result.status)
            assertEquals("pull-failure", result.reasonCode)
            assertEquals(1, result.received)
            assertEquals(1, result.applied)
            assertEquals(2, result.pages)
            assertEquals(2, transport.pullCalls.size)
            assertEquals(listOf("c0", "c1"), transport.pullCalls.map { it.first!!.value })
            assertEquals(1, store.commitCount)
            assertEquals(SyncCursor("c1"), store.committed)
            assertEquals(listOf("e1"), applier.calls.map { it.event.eventId })
        }

    @Test
    fun fetchFailureAfterMultipleCommitsReturnsHeldAndKeepsLastCommittedCursor() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            transport.pullPages.add(page(testEvent("e1"), next = "c1", hasMore = true))
            transport.pullPages.add(page(testEvent("e2"), next = "c2", hasMore = true))
            var fetchCount = 0
            transport.onPull = { _, _ ->
                fetchCount++
                if (fetchCount == 3) {
                    transport.pullException = RuntimeException("third fetch failed")
                }
            }

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.HELD, result.status)
            assertEquals("pull-failure", result.reasonCode)
            assertEquals(2, result.received)
            assertEquals(2, result.applied)
            assertEquals(3, result.pages)
            assertEquals(3, transport.pullCalls.size)
            assertEquals(
                listOf("c0", "c1", "c2"),
                transport.pullCalls.map { it.first!!.value },
            )
            assertEquals(2, store.commitCount)
            assertEquals(SyncCursor("c2"), store.committed)
            assertEquals(listOf("e1", "e2"), applier.calls.map { it.event.eventId })
        }

    @Test
    fun fetchFailureWithStaleLeaseAfterCommitReturnsScopeGone() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            transport.pullPages.add(page(testEvent("e1"), next = "c1", hasMore = true))
            var fetchCount = 0
            transport.onPull = { _, _ ->
                fetchCount++
                if (fetchCount == 2) {
                    store.liveLease = lease2
                    transport.pullException = RuntimeException("fetch failed after scope switch")
                }
            }

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.SCOPE_GONE, result.status)
            assertEquals("scope-gone", result.reasonCode)
            assertEquals(1, result.received)
            assertEquals(1, result.applied)
            assertEquals(2, result.pages)
            assertEquals(2, transport.pullCalls.size)
            assertEquals(1, store.commitCount)
            assertEquals(SyncCursor("c1"), store.committed)
            assertEquals(listOf("e1"), applier.calls.map { it.event.eventId })
        }

    @Test
    fun fetchCancellationIsRethrownWithoutCommit() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            transport.pullException = CancellationException("cancelled fetch")

            assertFailsWith<CancellationException> {
                phase(transport, store, applier).run(testScope)
            }

            assertEquals(1, transport.pullCalls.size)
            assertEquals(0, store.commitCount)
            assertEquals(SyncCursor("c0"), store.committed)
            assertTrue(applier.calls.isEmpty())
        }

    @Test
    fun corruptEventHoldsCursorAndShelvesUnreadableInboundDeadLetter() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val storage = InMemoryStorage()
            val applier = InMemoryApplier()
            applier.behavior = { _, _, event ->
                if (event.eventId == "bad") {
                    ApplyOutcome.Corrupt("undecodable")
                } else {
                    ApplyOutcome.Applied
                }
            }

            transport.pullPages.add(
                page(testEvent("e1"), testEvent("bad"), testEvent("e3"), next = "c1"),
            )

            val result = phase(transport, store, applier, storage).run(testScope)

            assertEquals(PullStatus.HELD, result.status)
            assertEquals(3, result.received)
            assertEquals(1, result.applied)
            assertEquals(0, store.commitCount)
            assertEquals(SyncCursor("c0"), store.committed)
            assertEquals(listOf("c0"), transport.pullCalls.map { it.first!!.value })

            val dead = storage.deadLetters.single()
            assertEquals(DeadLetterKind.UNREADABLE_INBOUND, dead.kind)
            assertEquals("bad", dead.operationId)
            assertEquals("Task", dead.documentType)
            assertEquals("doc-1", dead.documentId)
            assertEquals(1, dead.attempts)
            assertEquals(testEvent("bad").payload, dead.payload)
            assertEquals(2L, dead.documentVersion)
        }

    @Test
    fun retryableAndUnsupportedOutcomesHoldCursorWithoutDeadLetter() =
        runTest {
            for (unsafe in listOf(
                ApplyOutcome.RetryableFailure("busy"),
                ApplyOutcome.Unsupported("future-version"),
            )) {
                val transport = InMemoryTransport()
                val store =
                    InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
                val storage = InMemoryStorage()
                val applier = InMemoryApplier()
                applier.behavior = { _, _, _ -> unsafe }
                transport.pullPages.add(page(testEvent("e1"), next = "c1"))

                val result = phase(transport, store, applier, storage).run(testScope)

                assertEquals(PullStatus.HELD, result.status, "expected hold for $unsafe")
                assertEquals(0, store.commitCount)
                assertEquals(SyncCursor("c0"), store.committed)
                assertTrue(
                    storage.deadLetters.isEmpty(),
                    "retryable/unsupported are not inbound dead letters",
                )
            }
        }

    @Test
    fun staleLeaseDuringApplyReturnsScopeGoneAndDoesNotCommit() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(checkLease = true, liveLease = lease1)
            applier.onApply = { applier.liveLease = lease2 }
            transport.pullPages.add(page(testEvent("e1"), next = "c1"))

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.SCOPE_GONE, result.status)
            assertEquals(0, store.commitCount)
            assertEquals(SyncCursor("c0"), store.committed)
        }

    @Test
    fun staleLeaseAtCommitIsRejectedAndCursorDoesNotAdvance() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            // Scope is deleted/recreated after apply but before the conditional commit.
            applier.onApply = { store.liveLease = lease2 }
            transport.pullPages.add(page(testEvent("e1"), next = "c1", hasMore = false))

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.SCOPE_GONE, result.status)
            assertEquals(SyncCursor("c0"), store.committed)
            assertEquals(1, store.staleRejections)
        }

    @Test
    fun commitFailureWithLeaseMessageWhileLeaseCurrentReturnsHeldAndKeepsCursor() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            transport.pullPages.add(page(testEvent("e1"), next = "c1", hasMore = false))
            store.commitThrows = RuntimeException("lease write failed")

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.HELD, result.status)
            assertEquals("commit-failure", result.reasonCode)
            assertEquals(1, result.applied)
            assertEquals(1, store.commitCount)
            assertEquals(0, store.staleRejections)
            assertEquals(SyncCursor("c0"), store.committed)
        }

    @Test
    fun commitFailureAfterIncarnationChangeReturnsScopeGoneAndKeepsCursor() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            transport.pullPages.add(page(testEvent("e1"), next = "c1", hasMore = false))
            applier.onApply = { store.liveLease = lease2 }
            store.commitThrows = RuntimeException("storage write failed")

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.SCOPE_GONE, result.status)
            assertEquals("commit-failure", result.reasonCode)
            assertEquals(1, result.applied)
            assertEquals(1, store.commitCount)
            assertEquals(0, store.staleRejections)
            assertEquals(SyncCursor("c0"), store.committed)
        }

    @Test
    fun noLiveLeaseAtCaptureReturnsScopeGone() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = null)
            val applier = InMemoryApplier()

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.SCOPE_GONE, result.status)
            assertEquals(0, result.received)
            assertEquals(0, store.commitCount)
        }

    @Test
    fun crashAfterApplyBeforeCommitReplaysIdempotentlyThenCommits() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied, idempotent = true)
            val storage = InMemoryStorage()
            val clock = MutableWallClock()

            val events = listOf(testEvent("e1"), testEvent("e2"))
            transport.pullPages.add(PullPage(events, SyncCursor("c1"), false))

            // First run: events apply, but the cursor commit fails (crash before commit).
            store.commitThrows = RuntimeException("disk full")
            val first = phase(transport, store, applier, storage, clock).run(testScope)
            assertEquals(PullStatus.HELD, first.status)
            assertEquals(SyncCursor("c0"), store.committed)
            assertEquals(listOf("e1", "e2"), applier.calls.map { it.event.eventId })

            // Recover: commit works; the same page is re-fetched and re-applied (replay).
            store.commitThrows = null
            transport.pullPages.add(PullPage(events, SyncCursor("c1"), false))

            val second = phase(transport, store, applier, storage, clock).run(testScope)
            assertEquals(PullStatus.COMMITTED, second.status)
            assertEquals(SyncCursor("c1"), store.committed)

            // Events were delivered twice, but the idempotent applier applied each once.
            assertEquals(listOf("e1", "e2", "e1", "e2"), applier.calls.map { it.event.eventId })
            assertEquals(setOf("e1", "e2"), applier.appliedEventIds)
        }

    @Test
    fun hasMoreWithoutNextCursorHoldsWithoutApplyingCommittingOrRefetching() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            transport.pullPages.add(page(testEvent("e1"), next = null, hasMore = true))

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.HELD, result.status)
            assertEquals("invalid-page:has-more-without-next-cursor", result.reasonCode)
            assertEquals(0, result.applied)
            assertEquals(1, result.pages)
            assertTrue(applier.calls.isEmpty())
            assertEquals(0, store.commitCount)
            assertEquals(SyncCursor("c0"), store.committed)
            assertEquals(1, transport.pullCalls.size)
            assertEquals(
                "c0",
                transport.pullCalls
                    .single()
                    .first!!
                    .value,
            )
        }

    @Test
    fun finalPageWithEventsWithoutNextCursorHoldsWithoutApplyingOrCommitting() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            transport.pullPages.add(page(testEvent("e1"), next = null, hasMore = false))

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.HELD, result.status)
            assertEquals("invalid-page:events-without-next-cursor", result.reasonCode)
            assertEquals(1, result.received)
            assertEquals(0, result.applied)
            assertEquals(1, result.pages)
            assertTrue(applier.calls.isEmpty())
            assertEquals(0, store.commitCount)
            assertEquals(SyncCursor("c0"), store.committed)
            assertEquals(1, transport.pullCalls.size)
        }

    @Test
    fun finalPageWithEventsAndRepeatedCursorHoldsWithoutApplyingOrCommitting() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            transport.pullPages.add(page(testEvent("e1"), next = "c0", hasMore = false))

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.HELD, result.status)
            assertEquals("invalid-page:no-cursor-progress", result.reasonCode)
            assertEquals(1, result.received)
            assertEquals(0, result.applied)
            assertEquals(1, result.pages)
            assertTrue(applier.calls.isEmpty())
            assertEquals(0, store.commitCount)
            assertEquals(SyncCursor("c0"), store.committed)
            assertEquals(1, transport.pullCalls.size)
        }

    @Test
    fun finalPageWithEventsAndAdvancingCursorCommits() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            transport.pullPages.add(page(testEvent("e1"), next = "c1", hasMore = false))

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.COMMITTED, result.status)
            assertEquals(null, result.reasonCode)
            assertEquals(1, result.received)
            assertEquals(1, result.applied)
            assertEquals(1, result.pages)
            assertEquals(listOf("e1"), applier.calls.map { it.event.eventId })
            assertEquals(1, store.commitCount)
            assertEquals(SyncCursor("c1"), store.committed)
            assertEquals(1, transport.pullCalls.size)
        }

    @Test
    fun emptyFinalPageWithoutNextCursorCompletesWithoutApplyingOrCommitting() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            transport.pullPages.add(page(next = null, hasMore = false))

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.COMMITTED, result.status)
            assertEquals(0, result.received)
            assertEquals(0, result.applied)
            assertEquals(1, result.pages)
            assertTrue(applier.calls.isEmpty())
            assertEquals(0, store.commitCount)
            assertEquals(SyncCursor("c0"), store.committed)
            assertEquals(1, transport.pullCalls.size)
        }

    @Test
    fun emptyFinalPageWithRepeatedCursorCompletesWithoutCommitting() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            transport.pullPages.add(page(next = "c0", hasMore = false))

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.COMMITTED, result.status)
            assertEquals(0, result.received)
            assertEquals(0, result.applied)
            assertEquals(1, result.pages)
            assertTrue(applier.calls.isEmpty())
            assertEquals(0, store.commitCount)
            assertEquals(SyncCursor("c0"), store.committed)
            assertEquals(1, transport.pullCalls.size)
        }

    @Test
    fun emptyFinalPageWithAdvancingCursorCommitsProvidedCursor() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            transport.pullPages.add(page(next = "c1", hasMore = false))

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.COMMITTED, result.status)
            assertEquals(0, result.received)
            assertEquals(0, result.applied)
            assertEquals(1, result.pages)
            assertTrue(applier.calls.isEmpty())
            assertEquals(1, store.commitCount)
            assertEquals(SyncCursor("c1"), store.committed)
            assertEquals(1, transport.pullCalls.size)
        }

    @Test
    fun emptyPageWithHasMoreAndAdvancingCursorFetchesNextPage() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            transport.pullPages.add(page(next = "c1", hasMore = true))
            transport.pullPages.add(page(testEvent("e1"), next = "c2", hasMore = false))

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.COMMITTED, result.status)
            assertEquals(1, result.received)
            assertEquals(1, result.applied)
            assertEquals(2, result.pages)
            assertEquals(listOf("c0", "c1"), transport.pullCalls.map { it.first!!.value })
            assertEquals(2, store.commitCount)
            assertEquals(SyncCursor("c2"), store.committed)
            assertEquals(listOf("e1"), applier.calls.map { it.event.eventId })
        }

    @Test
    fun emptyPageWithHasMoreAndMaxPagesReachedHoldsCommittedCursor() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            transport.pullPages.add(page(next = "c1", hasMore = true))

            val result = phase(transport, store, applier, maxPages = 1).run(testScope)

            assertEquals(PullStatus.HELD, result.status)
            assertEquals("page-limit-reached", result.reasonCode)
            assertEquals(0, result.received)
            assertEquals(0, result.applied)
            assertEquals(1, result.pages)
            assertTrue(applier.calls.isEmpty())
            assertEquals(1, transport.pullCalls.size)
            assertEquals(1, store.commitCount)
            assertEquals(SyncCursor("c1"), store.committed)
        }

    @Test
    fun repeatedCursorWithHasMoreHoldsWithoutApplyingCommittingOrRefetching() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            transport.pullPages.add(page(testEvent("e1"), next = "c0", hasMore = true))

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.HELD, result.status)
            assertEquals("invalid-page:no-cursor-progress", result.reasonCode)
            assertEquals(0, result.applied)
            assertEquals(1, result.pages)
            assertTrue(applier.calls.isEmpty())
            assertEquals(0, store.commitCount)
            assertEquals(SyncCursor("c0"), store.committed)
            assertEquals(1, transport.pullCalls.size)
            assertEquals(
                "c0",
                transport.pullCalls
                    .single()
                    .first!!
                    .value,
            )
        }

    @Test
    fun pageLimitExhaustionWithHasMoreReturnsHeldButKeepsCommittedCursor() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            transport.pullPages.add(page(testEvent("e1"), next = "c1", hasMore = true))

            val result = phase(transport, store, applier, maxPages = 1).run(testScope)

            assertEquals(PullStatus.HELD, result.status)
            assertEquals("page-limit-reached", result.reasonCode)
            assertEquals(1, result.pages)
            assertEquals(1, result.received)
            assertEquals(1, result.applied)
            assertEquals(1, transport.pullCalls.size)
            assertEquals(listOf("e1"), applier.calls.map { it.event.eventId })
            assertEquals(1, store.commitCount)
            assertEquals(SyncCursor("c1"), store.committed)
        }

    @Test
    fun constructorRejectsNonPositivePageLimitAndMaxPages() {
        for (invalid in listOf(0, -1)) {
            assertFailsWith<IllegalArgumentException> {
                PullPhase(
                    InMemoryTransport(),
                    InMemoryCursorStore(),
                    InMemoryApplier(),
                    InMemoryStorage(),
                    MutableWallClock(),
                    pageLimit = invalid,
                )
            }
            assertFailsWith<IllegalArgumentException> {
                PullPhase(
                    InMemoryTransport(),
                    InMemoryCursorStore(),
                    InMemoryApplier(),
                    InMemoryStorage(),
                    MutableWallClock(),
                    maxPages = invalid,
                )
            }
        }
    }

    @Test
    fun firstPullRequestsWithNullCursorWhenNoCursorIsStoredYet() =
        runTest {
            val transport = InMemoryTransport()
            // No stored cursor: the request cursor is null, which is the adapter's
            // initial position and never an error.
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = null)
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            transport.pullPages.add(page(testEvent("e1"), next = "c1", hasMore = false))

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.COMMITTED, result.status)
            assertEquals(null, transport.pullCalls.single().first)
            assertEquals(1, transport.pullCalls.size)
            assertEquals(SyncCursor("c1"), store.committed)
            assertEquals(1, store.commitCount)
        }

    @Test
    fun positivePageLimitAndMaxPagesRemainAccepted() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1)
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            val pullPhase =
                PullPhase(
                    transport,
                    store,
                    applier,
                    InMemoryStorage(),
                    MutableWallClock(),
                    pageLimit = 1,
                    maxPages = 1,
                )

            val result = pullPhase.run(testScope)

            assertEquals(PullStatus.COMMITTED, result.status)
            assertEquals(1, transport.pullCalls.size)
            assertEquals(1, transport.pullCalls.single().second)
        }

    @Test
    fun staleLeaseBetweenPagesReturnsScopeGoneAndPreservesCommittedCursor() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            transport.pullPages.add(page(testEvent("e1"), next = "c1", hasMore = true))
            transport.pullPages.add(page(testEvent("e2"), next = "c2", hasMore = false))
            store.onCommit = { count ->
                if (count == 1) store.liveLease = lease2
            }

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.SCOPE_GONE, result.status)
            assertEquals(1, result.pages)
            assertEquals(1, result.applied)
            assertEquals(1, transport.pullCalls.size)
            assertEquals<List<SyncScopeLease>>(listOf(lease1), transport.pullLeases)
            assertEquals(1, store.commitCount)
            assertEquals(SyncCursor("c1"), store.committed)
            assertEquals(listOf("e1"), applier.calls.map { it.event.eventId })
        }

    @Test
    fun staleLeaseAfterFetchReturnsScopeGoneWithoutApplyingPage() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            transport.pullPages.add(page(testEvent("e1"), next = "c1", hasMore = false))
            transport.onPull = { _, _ -> store.liveLease = lease2 }

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.SCOPE_GONE, result.status)
            assertEquals(1, result.pages)
            assertEquals(0, result.applied)
            assertEquals(1, transport.pullCalls.size)
            assertEquals<List<SyncScopeLease>>(listOf(lease1), transport.pullLeases)
            assertTrue(applier.calls.isEmpty())
            assertEquals(0, store.commitCount)
            assertEquals(SyncCursor("c0"), store.committed)
        }

    @Test
    fun staleLeaseDuringPageApplyStopsBeforeCommit() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(checkLease = true, liveLease = lease1)
            applier.onApply = { event ->
                if (event.eventId == "e2") applier.liveLease = lease2
            }
            transport.pullPages.add(
                page(testEvent("e1"), testEvent("e2"), next = "c1", hasMore = false),
            )

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.SCOPE_GONE, result.status)
            assertEquals(2, result.received)
            assertEquals(1, result.applied)
            assertEquals(listOf("e1", "e2"), applier.calls.map { it.event.eventId })
            assertTrue(applier.calls.all { it.lease == lease1 })
            assertEquals(0, store.commitCount)
            assertEquals(SyncCursor("c0"), store.committed)
        }

    @Test
    fun staleLeaseAtShelveBoundaryDoesNotDeadLetterCorruptEventAndReturnsScopeGone() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val storage = InMemoryStorage()
            storage.liveLease = lease1
            val applier = InMemoryApplier()
            applier.behavior = { _, _, event ->
                if (event.eventId == "bad") {
                    ApplyOutcome.Corrupt("undecodable")
                } else {
                    ApplyOutcome.Applied
                }
            }
            transport.pullPages.add(
                page(testEvent("e1"), testEvent("bad"), next = "c1", hasMore = false),
            )
            storage.beforeShelve = {
                store.liveLease = lease2
                storage.liveLease = lease2
            }

            val result = phase(transport, store, applier, storage).run(testScope)

            assertEquals(PullStatus.SCOPE_GONE, result.status)
            assertEquals(2, result.received)
            assertEquals(1, result.applied)
            assertEquals(1, storage.staleShelveRejections)
            assertTrue(storage.deadLetters.isEmpty())
            assertTrue(storage.shelveCalls.isEmpty())
            assertEquals(0, store.commitCount)
            assertEquals(SyncCursor("c0"), store.committed)
        }

    @Test
    fun restartedPullWithNewLeaseCanCommitFromPreviousCursor() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            val pullPhase = phase(transport, store, applier)
            transport.pullPages.add(page(testEvent("e1"), next = "c1", hasMore = false))

            val first = pullPhase.run(testScope)
            assertEquals(PullStatus.COMMITTED, first.status)
            assertEquals(SyncCursor("c1"), store.committed)

            store.liveLease = lease2
            transport.pullPages.add(page(testEvent("e2"), next = "c2", hasMore = false))
            val second = pullPhase.run(testScope)

            assertEquals(PullStatus.COMMITTED, second.status)
            assertEquals(SyncCursor("c2"), store.committed)
            assertEquals(
                listOf("c0", "c1"),
                transport.pullCalls.map { it.first!!.value },
            )
            assertEquals<List<SyncScopeLease>>(listOf(lease1, lease2), transport.pullLeases)
            assertEquals(listOf("e1", "e2"), applier.calls.map { it.event.eventId })
            assertEquals<List<SyncScopeLease>>(
                listOf(lease1, lease2),
                applier.calls.map { it.lease },
            )
        }

    @Test
    fun corruptInboundEventWithIdMatchingOutboundPatchDoesNotRemoveOutbox() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val storage = InMemoryStorage()
            storage.seedOutbox(outboxRecord("P1"))
            storage.seedShadow(shadowRecord(inFlightPatchId = "P1"))
            storage.claimed.add("P1")
            val applier = InMemoryApplier()
            applier.behavior = { _, _, event ->
                if (event.eventId == "P1") {
                    ApplyOutcome.Corrupt("undecodable")
                } else {
                    ApplyOutcome.Applied
                }
            }
            transport.pullPages.add(page(testEvent("P1"), next = "c1"))

            val result = phase(transport, store, applier, storage).run(testScope)

            assertEquals(PullStatus.HELD, result.status)
            val dead = storage.deadLetters.single()
            assertEquals(DeadLetterKind.UNREADABLE_INBOUND, dead.kind)
            assertEquals("P1", dead.operationId)
            assertTrue("P1" in storage.outbox)
            assertEquals(0, storage.outbox["P1"]!!.attempt)
            val shadow = storage.shadows[storage.shadowKey(testScope, "Task", "doc-1")]!!
            assertEquals("P1", shadow.inFlightPatchId)
            assertEquals(1L, shadow.confirmedVersion)
            assertTrue("P1" in storage.claimed)
        }

    @Test
    fun fetchExceptionReasonCodeOmitsSecretText() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier()
            transport.pullException =
                RuntimeException("secret-token=top-secret url=https://host?password=top-secret")

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.FAILED, result.status)
            assertEquals("pull-failure", result.reasonCode)
            assertFalse(result.reasonCode!!.contains("top-secret"))
            assertEquals(0, store.commitCount)
            assertEquals(SyncCursor("c0"), store.committed)
        }

    @Test
    fun commitExceptionReasonCodeOmitsSecretText() =
        runTest {
            val transport = InMemoryTransport()
            val store = InMemoryCursorStore(liveLease = lease1, initialCursor = SyncCursor("c0"))
            val applier = InMemoryApplier(outcome = ApplyOutcome.Applied)
            transport.pullPages.add(page(testEvent("e1"), next = "c1", hasMore = false))
            store.commitThrows =
                RuntimeException("secret-token=top-secret url=https://host?password=top-secret")

            val result = phase(transport, store, applier).run(testScope)

            assertEquals(PullStatus.HELD, result.status)
            assertEquals("commit-failure", result.reasonCode)
            assertFalse(result.reasonCode!!.contains("top-secret"))
            assertEquals(1, store.commitCount)
            assertEquals(SyncCursor("c0"), store.committed)
        }
}
