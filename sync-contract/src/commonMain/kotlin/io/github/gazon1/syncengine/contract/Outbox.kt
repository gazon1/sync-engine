package io.github.gazon1.syncengine.contract

import kotlinx.serialization.Serializable

/**
 * A claimed/queued outbound patch record. [scope] is the record's original
 * persistence partition and must survive claim, settlement, retry, dead-letter
 * and release unchanged. [patch.patchId] is the stable operation identity and
 * must uniquely identify this outbox record within a mixed push batch.
 */
@Serializable
public data class SyncOutboxRecord(
    val scope: SyncScope,
    val patch: SyncPatch,
    val createdAtEpochMillis: Long,
    val attempt: Int,
) {
    init {
        require(createdAtEpochMillis >= 0) { "createdAtEpochMillis must not be negative" }
        require(attempt >= 0) { "attempt must not be negative" }
    }
}

/**
 * Shadow state used for patch coalescing and stale-response protection.
 * [inFlightPatchId] is the exact marker for the patch currently sent but not
 * yet settled. Settlement must match the original shadow scope, the outbox
 * record's document identity and this marker exactly; a missing shadow/record
 * or absent/different marker cannot match, so an older response cannot confirm
 * or clear a newer marker.
 */
@Serializable
public data class SyncShadowRecord(
    val scope: SyncScope,
    val documentType: String,
    val documentId: String,
    val confirmedVersion: Long?,
    val confirmedFields: Map<String, SyncValue>,
    val inFlightPatchId: String?,
) {
    init {
        require(documentType.isNotBlank()) { "documentType must not be blank" }
        require(documentId.isNotBlank()) { "documentId must not be blank" }
        require(confirmedVersion == null || confirmedVersion >= 0) {
            "confirmedVersion must be null or non-negative"
        }
        require(inFlightPatchId == null || inFlightPatchId.isNotBlank()) {
            "inFlightPatchId must be null or non-blank"
        }
        require(confirmedFields.keys.all { it.isNotBlank() }) {
            "confirmed field names must not be blank"
        }
    }
}

/**
 * Dead-letter categories remain distinguishable:
 * - [RETRY_BUDGET_EXHAUSTED]: outbound retries spent; returnable under the
 *   existing manual flow.
 * - [TERMINAL_OUTBOUND_REJECTION]: definitive server rejection; not returnable.
 * - [UNREADABLE_INBOUND]: an inbound event could not be decoded/validated; not returnable.
 */
@Serializable
public enum class DeadLetterKind {
    RETRY_BUDGET_EXHAUSTED,
    TERMINAL_OUTBOUND_REJECTION,
    UNREADABLE_INBOUND,
}

/** A dead-lettered operation. */
@Serializable
public data class SyncDeadLetterRecord(
    val scope: SyncScope,
    val operationId: String,
    val kind: DeadLetterKind,
    val reasonCode: String,
    val createdAtEpochMillis: Long,
) {
    init {
        require(operationId.isNotBlank()) { "operationId must not be blank" }
        require(reasonCode.isNotBlank()) { "reasonCode must not be blank" }
        require(createdAtEpochMillis >= 0) { "createdAtEpochMillis must not be negative" }
    }
}
