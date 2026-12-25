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
    val cycleId: String?,
    val operationId: String?,
    val stage: SyncDiagnosticStage,
    val outcome: SyncDiagnosticOutcome,
    val durationNanos: Long? = null,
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

/** Pipeline stages the engine can emit diagnostics for. */
public enum class SyncDiagnosticStage {
    CYCLE,
    COORDINATION,
    ENQUEUE,
    CLAIM,
    PUSH,
    SETTLE,
    PULL,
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
