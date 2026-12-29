package io.github.gazon1.syncengine.contract

/**
 * A typed, payload-free diagnostics event. It carries only opaque correlation
 * ids, stage/outcome vocabulary, an optional elapsed duration and a stable
 * reason code. Correlation ids are scope-safe: they trace events within the
 * in-process runtime and must never contain or encode owner/profile ids,
 * credentials, document ids, raw document payloads or personal data.
 *
 * This is an in-process observability DTO, not a wire or persistence value, so
 * it is not part of the serializable contract.
 */
public data class SyncDiagnosticEvent(
    /**
     * The identity of the synchronization cycle the event belongs to, or null
     * when the stage ran outside a cycle. The same id correlates the events of
     * the coordinator, the push and the pull of one cycle.
     */
    val cycleId: String?,
    /**
     * The correlation id of the operation the event is about - a patch id, an
     * event id or another opaque operation identity - or null when the stage
     * has no such identity. It is never an owner, profile or document id.
     */
    val operationId: String?,
    /** The stage that emitted the event. */
    val stage: SyncDiagnosticStage,
    /** The typed outcome of the stage. */
    val outcome: SyncDiagnosticOutcome,
    /**
     * The elapsed duration of the stage in nanoseconds, or null when the
     * stage did not measure one. The duration comes from the monotonic clock,
     * never from the wall clock, so a clock rollback cannot make it negative.
     */
    val durationNanos: Long? = null,
    /**
     * A stable, non-sensitive code of the outcome, or null when the outcome
     * needs no further explanation. It never carries a payload.
     */
    val reasonCode: String? = null,
) {
    init {
        require(cycleId == null || cycleId.isNotBlank()) {
            "cycleId must be null or non-blank"
        }
        require(operationId == null || operationId.isNotBlank()) {
            "operationId must be null or non-blank"
        }
        require(durationNanos == null || durationNanos >= 0) {
            "durationNanos must be null or non-negative"
        }
        require(reasonCode == null || reasonCode.isNotBlank()) {
            "reasonCode must be null or non-blank"
        }
    }
}

/**
 * Pipeline stages the engine can emit diagnostics for. Producers are fixed:
 * CYCLE/COORDINATION belong to SyncEngine; CLAIM, TRANSPORT, PUSH, SETTLE and aggregate
 * Push lifecycle belong to PushPhase; PULL, FETCH, VALIDATE, APPLY and COMMIT
 * belong to PullPhase. ENQUEUE and HLC belong to consumer-owned enqueue/HLC
 * producers; SCOPE is emitted by the phase that detects lease loss.
 */
public enum class SyncDiagnosticStage {
    CYCLE,
    COORDINATION,
    ENQUEUE,
    CLAIM,
    TRANSPORT,
    PUSH,
    SETTLE,
    PULL,
    FETCH,
    VALIDATE,
    APPLY,
    COMMIT,
    SCOPE,
    HLC,
}

/** Diagnostic outcomes. */
public enum class SyncDiagnosticOutcome {
    STARTED,
    SUCCEEDED,
    FAILED,
    RETRYING,
    CANCELLED,
    HELD,
    SKIPPED,
    SUPERSEDED,
    UNKNOWN,
}
