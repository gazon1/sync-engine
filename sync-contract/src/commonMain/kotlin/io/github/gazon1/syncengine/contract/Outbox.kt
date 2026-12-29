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
    /**
     * The partition the record belongs to. It stays unchanged through claim,
     * settlement, retry, dead-letter and release.
     */
    val scope: SyncScope,
    /**
     * The outbound patch. Its `patchId` is the stable operation identity and
     * must uniquely identify this record within a mixed push batch. A retry
     * of the same operation keeps that id; it is the identity a deduplicating
     * server keys on, and its stability is not an exactly-once guarantee.
     */
    val patch: SyncPatch,
    /**
     * The wall-clock time the record was enqueued at, in epoch milliseconds.
     * It is a persisted timestamp, not a duration, and it never moves back.
     */
    val createdAtEpochMillis: Long,
    /**
     * How many delivery attempts the record already used. The engine keeps
     * the retry budget of the operation across retries; a claim does not
     * reset it.
     */
    val attempt: Int,
) {
    init {
        require(createdAtEpochMillis >= 0) { "createdAtEpochMillis must not be negative" }
        require(attempt >= 0) { "attempt must not be negative" }
    }
}

/**
 * Shadow state used for patch coalescing and stale-response protection.
 * [confirmedFields] is the state the server is known to hold. [inFlightFields]
 * is the pending document the queued patch would produce, carried so the
 * persistence adapter can store the exact pending state and promote it to
 * confirmed on an accepted response without re-deriving it.
 * [inFlightPatchId] is the exact marker for the patch currently sent but not
 * yet settled: it is the patch id of that patch, and it is the marker the engine
 * submits for it (`SyncInFlightMarker(patchId)`). Settlement must match the
 * original shadow scope, the outbox record's document identity and this marker
 * exactly; a missing shadow/record or absent/different marker cannot match, so
 * an older response cannot confirm or clear a newer marker.
 */
@Serializable
public data class SyncShadowRecord(
    /** The partition the shadow belongs to; it never changes. */
    val scope: SyncScope,
    /** The stable document-type key of the shadowed document. */
    val documentType: String,
    /** The stable document id of the shadowed document. */
    val documentId: String,
    /**
     * The version the server is known to hold, or null when the consumer has
     * no confirmed version yet.
     */
    val confirmedVersion: Long?,
    /** The field state the server is known to hold. */
    val confirmedFields: Map<String, SyncValue>,
    /**
     * The patch id of the patch that is currently in flight, or null when no
     * patch is in flight. It is the marker the settlement compares against.
     */
    val inFlightPatchId: String?,
    /**
     * The pending field state the in-flight patch would produce, or null when
     * no patch is in flight. It is promoted to the confirmed state when the
     * patch is accepted.
     */
    val inFlightFields: Map<String, SyncValue>? = null,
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
        require(inFlightFields == null || inFlightFields.keys.all { it.isNotBlank() }) {
            "in-flight field names must not be blank"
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

/**
 * A dead-lettered operation.
 *
 * [operationId] is the patch id for outbound work or the event id for inbound
 * work. [documentType] and [documentId] identify the affected document so the
 * adapter can populate its existing scoped shelf columns without re-reading
 * the outbox. [attempts] is the failed-delivery count that reached the shelf
 * (the retry budget state for outbound work; the delivery count for an inbound
 * event). [payload] preserves the unreadable inbound event value losslessly
 * when known; outbound work is serialized by the adapter from its outbox row.
 * [documentVersion] is the adapter-defined event version/log position for an
 * inbound event and is null for outbound work.
 */
@Serializable
public data class SyncDeadLetterRecord(
    /** The partition the dead letter belongs to. */
    val scope: SyncScope,
    /**
     * The stable identity of the dead-lettered operation: the patch id for
     * outbound work, the event id for inbound work.
     */
    val operationId: String,
    /** The category of the dead letter, which decides whether it is returnable. */
    val kind: DeadLetterKind,
    /** A stable, non-sensitive reason code of the failure. */
    val reasonCode: String,
    /**
     * The wall-clock time the record was shelved at, in epoch milliseconds.
     */
    val createdAtEpochMillis: Long,
    /** The document-type key of the affected document. */
    val documentType: String,
    /** The document id of the affected document. */
    val documentId: String,
    /**
     * The number of failed deliveries that reached the shelf. It is the retry
     * budget state for outbound work and the delivery count for an inbound
     * event.
     */
    val attempts: Int,
    /**
     * The unreadable inbound event, preserved losslessly when it is known.
     * Outbound work is serialized by the adapter from its outbox row, so the
     * value is null there.
     */
    val payload: SyncValue? = null,
    /**
     * The adapter-defined event version or log position of an inbound event,
     * and null for outbound work.
     */
    val documentVersion: Long? = null,
) {
    init {
        require(operationId.isNotBlank()) { "operationId must not be blank" }
        require(reasonCode.isNotBlank()) { "reasonCode must not be blank" }
        require(createdAtEpochMillis >= 0) { "createdAtEpochMillis must not be negative" }
        require(documentType.isNotBlank()) { "documentType must not be blank" }
        require(documentId.isNotBlank()) { "documentId must not be blank" }
        require(attempts >= 1) { "attempts must be positive: $attempts" }
        require(documentVersion == null || documentVersion >= 0) {
            "documentVersion must be null or non-negative"
        }
    }
}
