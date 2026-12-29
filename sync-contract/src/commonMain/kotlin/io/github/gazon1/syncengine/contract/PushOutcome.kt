package io.github.gazon1.syncengine.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Per-patch delivery outcome. A batch result is a list of these; partial
 * success is valid and each outcome settles independently.
 *
 * - [Accepted]: the server accepted the patch, optionally reporting a version.
 * - [Conflict]: optimistic-concurrency / lost-race outcome; not a terminal rejection.
 * - [TerminalRejected]: definitive rejection; the patch must not be retried as-is.
 * - [RetryableFailure]: a transient failure; retry preserves patch identity and budget.
 * - [DeliveryUnknown]: the request may have reached the server; the outcome is
 *   ambiguous and retry must preserve the patch id rather than assume rejection.
 */
@Serializable
public sealed interface PushOutcome {
    /**
     * The stable identity of the operation this outcome belongs to. The
     * engine keeps it across retries: a retry of the same operation carries
     * the same patch id, and a batch result may not repeat it.
     *
     * The id is the deduplication identity of the operation for a server that
     * deduplicates, and the library uses it to key the settlement. Its
     * stability does not make the delivery exactly-once: the server owns that
     * guarantee.
     */
    public val patchId: String

    /**
     * The server accepted the patch. [serverVersion] is the version the
     * server assigned, or null when the server did not report one; the
     * consumer promotes its shadow to that version when it is known.
     */
    @Serializable
    @SerialName("Accepted")
    public data class Accepted(
        override val patchId: String,
        /**
         * The version the server assigned, or null when the server did not
         * report one.
         */
        val serverVersion: Long?,
    ) : PushOutcome {
        init {
            require(patchId.isNotBlank()) { "patchId must not be blank" }
            require(serverVersion == null || serverVersion >= 0) {
                "serverVersion must be null or non-negative"
            }
        }
    }

    /**
     * The patch lost an optimistic-concurrency race. This is not a terminal
     * rejection: the operation keeps its identity and its retry budget, and
     * the conflict is resolved by the consumer on the next attempt.
     *
     * [serverVersion] is the version the server holds, or null when the
     * server did not report one.
     */
    @Serializable
    @SerialName("Conflict")
    public data class Conflict(
        override val patchId: String,
        /**
         * The version the server holds, or null when the server did not report
         * one.
         */
        val serverVersion: Long?,
    ) : PushOutcome {
        init {
            require(patchId.isNotBlank()) { "patchId must not be blank" }
            require(serverVersion == null || serverVersion >= 0) {
                "serverVersion must be null or non-negative"
            }
        }
    }

    /**
     * The server rejected the patch definitively. The operation must not be
     * retried as-is: the engine shelves it as a terminal outbound rejection.
     *
     * [reasonCode] is a stable, non-sensitive code of the server's choice.
     */
    @Serializable
    @SerialName("TerminalRejected")
    public data class TerminalRejected(
        override val patchId: String,
        /** A stable, non-sensitive code of the rejection. */
        val reasonCode: String,
    ) : PushOutcome {
        init {
            require(patchId.isNotBlank()) { "patchId must not be blank" }
            require(reasonCode.isNotBlank()) { "reasonCode must not be blank" }
        }
    }

    /**
     * The server failed transiently. The operation keeps its identity and its
     * remaining retry budget; the engine releases the claim and retries it
     * later.
     *
     * [reasonCode] is a stable, non-sensitive code of the server's choice.
     */
    @Serializable
    @SerialName("RetryableFailure")
    public data class RetryableFailure(
        override val patchId: String,
        /** A stable, non-sensitive code of the transient failure. */
        val reasonCode: String,
    ) : PushOutcome {
        init {
            require(patchId.isNotBlank()) { "patchId must not be blank" }
            require(reasonCode.isNotBlank()) { "reasonCode must not be blank" }
        }
    }

    /**
     * The request may have reached the server, but the response was lost. The
     * outcome is ambiguous and is deliberately distinct from a rejection. The
     * delivery and the application status of the patch are unknown; a timeout
     * after the request was sent is not evidence of rejection. The operation
     * keeps its identity, so a later attempt cannot settle it as if it had
     * never been delivered.
     *
     * [reasonCode] is a stable, non-sensitive code of the transport's choice.
     */
    @Serializable
    @SerialName("DeliveryUnknown")
    public data class DeliveryUnknown(
        override val patchId: String,
        /** A stable, non-sensitive code of the ambiguous delivery. */
        val reasonCode: String,
    ) : PushOutcome {
        init {
            require(patchId.isNotBlank()) { "patchId must not be blank" }
            require(reasonCode.isNotBlank()) { "reasonCode must not be blank" }
        }
    }
}

/**
 * The result of one push request. Outcomes are per patch and settle
 * independently. A response that repeats a patch id is a protocol failure:
 * duplicate ids are rejected at the response boundary rather than collapsed.
 */
@Serializable
public data class PushBatchResult(
    /**
     * The per-patch outcomes of the batch. Every patch of the batch settles
     * on exactly one outcome; a partial result is valid.
     */
    val outcomes: List<PushOutcome>,
) {
    init {
        val patchIds = outcomes.map { it.patchId }
        require(patchIds.size == patchIds.toSet().size) {
            "push batch outcomes must not contain duplicate patch IDs: $patchIds"
        }
    }
}
