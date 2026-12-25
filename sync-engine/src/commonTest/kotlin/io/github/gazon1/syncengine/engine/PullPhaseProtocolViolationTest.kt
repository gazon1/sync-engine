package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.PullPage
import io.github.gazon1.syncengine.contract.SyncCursor
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The protocol violations of a fetched page.
 *
 * A page that does not advance the cursor while it claims more to come, or that
 * carries events without a next cursor, is a protocol error and not a no-op:
 * the phase holds the cursor, applies nothing, commits nothing and does not ask
 * for the same page again. A transport failure is not a protocol violation; it
 * is a failed fetch.
 */
class PullPhaseProtocolViolationTest {
    private val lease = TestLease("incarnation-1")

    private data class Violation(
        val name: String,
        val page: PullPage,
        val expectedReason: String,
    )

    private val violations =
        listOf(
            Violation(
                name = "more to come without a next cursor",
                page = PullPage(emptyList(), null, true),
                expectedReason = "invalid-page:has-more-without-next-cursor",
            ),
            Violation(
                name = "more to come with a repeated cursor",
                page = PullPage(emptyList(), SyncCursor("c0"), true),
                expectedReason = "invalid-page:no-cursor-progress",
            ),
            Violation(
                name = "events without a next cursor",
                page = PullPage(listOf(testEvent("e1")), null, false),
                expectedReason = "invalid-page:events-without-next-cursor",
            ),
            Violation(
                name = "events with a repeated cursor",
                page = PullPage(listOf(testEvent("e1")), SyncCursor("c0"), false),
                expectedReason = "invalid-page:no-cursor-progress",
            ),
            Violation(
                name = "events, more to come and no next cursor",
                page = PullPage(listOf(testEvent("e1")), null, true),
                expectedReason = "invalid-page:has-more-without-next-cursor",
            ),
        )

    @Test
    fun everyProtocolViolationHoldsTheCursorWithoutApplyingOrCommitting() =
        runTest {
            for (violation in violations) {
                val transport = InMemoryTransport()
                transport.pullPages.add(violation.page)
                val store =
                    InMemoryCursorStore(
                        liveLease = lease,
                        initialCursor = SyncCursor("c0"),
                    )
                val applier = InMemoryApplier()
                val phase =
                    PullPhase(transport, store, applier, InMemoryStorage(), MutableWallClock())

                val result = phase.run(testScope)

                assertEquals(PullStatus.HELD, result.status, violation.name)
                assertEquals(violation.expectedReason, result.reasonCode, violation.name)
                assertEquals(0, result.applied, violation.name)
                assertEquals(0, store.commitCount, violation.name)
                assertEquals(SyncCursor("c0"), store.committed, violation.name)
                assertEquals(0, applier.calls.size, violation.name)
            }
        }

    @Test
    fun aProtocolViolationIsNotRefetched() =
        runTest {
            for (violation in violations) {
                val transport = InMemoryTransport()
                transport.pullPages.add(violation.page)
                val store =
                    InMemoryCursorStore(
                        liveLease = lease,
                        initialCursor = SyncCursor("c0"),
                    )
                val phase =
                    PullPhase(
                        transport,
                        store,
                        InMemoryApplier(),
                        InMemoryStorage(),
                        MutableWallClock(),
                    )

                phase.run(testScope)

                // The next request would return the same page, so the phase asks
                // exactly once.
                assertEquals(1, transport.pullCalls.size, violation.name)
                assertEquals(SyncCursor("c0"), transport.pullCalls.single().first, violation.name)
            }
        }

    @Test
    fun aTransportFailureIsAFailedFetchAndNotAProtocolViolation() =
        runTest {
            val transport = InMemoryTransport()
            transport.pullException = IllegalStateException("network down")
            val store = InMemoryCursorStore(liveLease = lease, initialCursor = SyncCursor("c0"))
            val phase =
                PullPhase(
                    transport,
                    store,
                    InMemoryApplier(),
                    InMemoryStorage(),
                    MutableWallClock(),
                )

            val result = phase.run(testScope)

            assertEquals(PullStatus.FAILED, result.status)
            assertEquals("pull-failure", result.reasonCode)
            assertEquals(0, store.commitCount)
            assertEquals(SyncCursor("c0"), store.committed)
        }
}
