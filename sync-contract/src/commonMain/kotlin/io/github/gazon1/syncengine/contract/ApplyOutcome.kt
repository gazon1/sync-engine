package io.github.gazon1.syncengine.contract

/**
 * A captured cursor checkpoint paired with the opaque scope incarnation
 * lease that was live at capture time. The lease is carried unchanged through
 * event application and the conditional cursor commit. It is not serializable
 * because the lease is an opaque consumer-owned token.
 */
public data class CursorCheckpoint(
    val scope: SyncScope,
    val cursor: SyncCursor?,
    val lease: SyncScopeLease,
)

/**
 * The result of applying one pull event.
 *
 * Only [Applied], [Skipped] and [Superseded] are safe for the cursor to advance
 * past. [RetryableFailure], [Corrupt], [Unsupported] and [ScopeGone] hold the
 * cursor at the last safe checkpoint. These types are in-memory engine
 * results and are not serialized.
 */
public sealed interface ApplyOutcome {
    public data object Applied : ApplyOutcome

    public data object Skipped : ApplyOutcome

    public data object Superseded : ApplyOutcome

    public data class RetryableFailure(
        val reasonCode: String,
    ) : ApplyOutcome {
        init {
            require(reasonCode.isNotBlank()) { "reasonCode must not be blank" }
        }
    }

    public data class Corrupt(
        val reasonCode: String,
    ) : ApplyOutcome {
        init {
            require(reasonCode.isNotBlank()) { "reasonCode must not be blank" }
        }
    }

    public data class Unsupported(
        val reasonCode: String,
    ) : ApplyOutcome {
        init {
            require(reasonCode.isNotBlank()) { "reasonCode must not be blank" }
        }
    }

    public data object ScopeGone : ApplyOutcome
}
