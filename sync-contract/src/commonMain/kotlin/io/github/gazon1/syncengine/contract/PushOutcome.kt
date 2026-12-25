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
    public val patchId: String

    @Serializable
    @SerialName("Accepted")
    public data class Accepted(
        override val patchId: String,
        val serverVersion: Long?,
    ) : PushOutcome {
        init {
            require(patchId.isNotBlank()) { "patchId must not be blank" }
            require(serverVersion == null || serverVersion >= 0) {
                "serverVersion must be null or non-negative"
            }
        }
    }

    @Serializable
    @SerialName("Conflict")
    public data class Conflict(
        override val patchId: String,
        val serverVersion: Long?,
    ) : PushOutcome {
        init {
            require(patchId.isNotBlank()) { "patchId must not be blank" }
            require(serverVersion == null || serverVersion >= 0) {
                "serverVersion must be null or non-negative"
            }
        }
    }

    @Serializable
    @SerialName("TerminalRejected")
    public data class TerminalRejected(
        override val patchId: String,
        val reasonCode: String,
    ) : PushOutcome {
        init {
            require(patchId.isNotBlank()) { "patchId must not be blank" }
            require(reasonCode.isNotBlank()) { "reasonCode must not be blank" }
        }
    }

    @Serializable
    @SerialName("RetryableFailure")
    public data class RetryableFailure(
        override val patchId: String,
        val reasonCode: String,
    ) : PushOutcome {
        init {
            require(patchId.isNotBlank()) { "patchId must not be blank" }
            require(reasonCode.isNotBlank()) { "reasonCode must not be blank" }
        }
    }

    @Serializable
    @SerialName("DeliveryUnknown")
    public data class DeliveryUnknown(
        override val patchId: String,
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
    val outcomes: List<PushOutcome>,
) {
    init {
        val patchIds = outcomes.map { it.patchId }
        require(patchIds.size == patchIds.toSet().size) {
            "push batch outcomes must not contain duplicate patch IDs: $patchIds"
        }
    }
}
