package io.github.gazon1.syncengine.contract

/**
 * A live scope's cursor paired with the opaque incarnation lease that was live
 * at capture time. [cursor] is null when this live scope has not committed a
 * cursor yet. Absence of a live scope is represented by `SyncCursorStore.capture`
 * returning null, never by a checkpoint with a null lease. The lease is carried
 * unchanged through event application and conditional cursor commit.
 */
public data class CursorCheckpoint(
    /** The scope the checkpoint belongs to. */
    val scope: SyncScope,
    /**
     * The cursor at capture time, or null when the scope had no cursor yet.
     */
    val cursor: SyncCursor?,
    /**
     * The lease of the live scope incarnation at capture time. It is carried
     * unchanged through the apply and the commit.
     */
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
    /**
     * The event was applied to the consumer's state. The cursor may advance
     * past the event. This is the only outcome that reports a mutation.
     */
    public data object Applied : ApplyOutcome

    /**
     * The applier deliberately skipped the event without an error, for
     * example because the document is unknown to the consumer. The cursor may
     * advance past the event: skipping is a decision, not a failure.
     */
    public data object Skipped : ApplyOutcome

    /**
     * A newer version of the document was already applied, so this event is
     * obsolete. The cursor may advance past the event.
     */
    public data object Superseded : ApplyOutcome

    /**
     * The applier failed with a transient error. The cursor holds at the last
     * safe checkpoint, and the event is offered again by the next pull.
     *
     * [reasonCode] is a stable, non-sensitive code of the consumer's choice;
     * it must not carry a payload or a private identifier.
     */
    public data class RetryableFailure(
        /** A stable, non-sensitive code of the transient failure. */
        val reasonCode: String,
    ) : ApplyOutcome {
        init {
            require(reasonCode.isNotBlank()) { "reasonCode must not be blank" }
        }
    }

    /**
     * The event is corrupt and cannot be interpreted. The cursor holds at the
     * last safe checkpoint and the engine shelves the event as an unreadable
     * inbound dead letter.
     *
     * [reasonCode] is a stable, non-sensitive code of the consumer's choice.
     */
    public data class Corrupt(
        /** A stable, non-sensitive code of the corruption. */
        val reasonCode: String,
    ) : ApplyOutcome {
        init {
            require(reasonCode.isNotBlank()) { "reasonCode must not be blank" }
        }
    }

    /**
     * The event is well-formed but the consumer does not support it. The
     * cursor holds at the last safe checkpoint; the event is not applied and
     * not retried as-is.
     *
     * [reasonCode] is a stable, non-sensitive code of the consumer's choice.
     */
    public data class Unsupported(
        /** A stable, non-sensitive code of the unsupported event. */
        val reasonCode: String,
    ) : ApplyOutcome {
        init {
            require(reasonCode.isNotBlank()) { "reasonCode must not be blank" }
        }
    }

    /**
     * The scope disappeared while the event was applied, for example because
     * the profile was deleted or the account switched. The cursor holds, the
     * cycle is abandoned for that scope and no further work of the old
     * incarnation may be settled.
     */
    public data object ScopeGone : ApplyOutcome
}
