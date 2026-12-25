package io.github.gazon1.syncengine.contract

import kotlinx.serialization.Serializable

/** An outbound patch for one document. [baseVersion] is null for a new document. */
@Serializable
public data class SyncPatch(
    val patchId: String,
    val documentType: String,
    val documentId: String,
    val baseVersion: Long?,
    val operations: List<PatchOperation>,
    val timestamp: HlcTimestamp,
) {
    init {
        require(patchId.isNotBlank()) { "patchId must not be blank" }
        require(documentType.isNotBlank()) { "documentType must not be blank" }
        require(documentId.isNotBlank()) { "documentId must not be blank" }
        require(baseVersion == null || baseVersion >= 0) {
            "baseVersion must be null or non-negative"
        }
    }
}

/**
 * One outbound patch paired with the local persistence scope its outbox record
 * came from. A push batch may contain the active profile scope and the same
 * owner's account scope, so the transport adapter needs the scope per patch for
 * routing metadata. The adapter must not serialize [scope]'s owner id as server
 * authorization identity.
 */
@Serializable
public data class SyncScopedPatch(
    val scope: SyncScope,
    val patch: SyncPatch,
)

/** How a pulled document event changes the local document. */
@Serializable
public enum class SyncEventKind {
    CREATED,
    UPDATED,
    DELETED,
    RESTORED,

    /**
     * An event whose wire kind this build does not recognize. Adapters pass it
     * through so the applier can return [ApplyOutcome.Unsupported] and hold the
     * cursor instead of dropping the event.
     */
    UNKNOWN,
}

/**
 * A remote event applied in server order during pull.
 *
 * [payload] is the post-merge event value carried by the server as a lossless
 * [SyncValue]: an object represents the document, while a non-object value is
 * preserved so the consumer adapter can classify an unreadable payload rather
 * than lose it. [timestamp] is the producer HLC and may be absent on legacy
 * events. [eventId] is the stable server event identity (the consumer adapter
 * may encode the log position in it); [version] is the consumer-defined
 * document version. [protocolVersion] and [profileId] are wire metadata the
 * engine does not interpret: an empty [profileId] has adapter-defined legacy
 * semantics and is not the account scope of [SyncScope].
 */
@Serializable
public data class SyncEvent(
    val eventId: String,
    val documentType: String,
    val documentId: String,
    val version: Long,
    val kind: SyncEventKind,
    val timestamp: HlcTimestamp? = null,
    val payload: SyncValue? = null,
    val protocolVersion: Int = 1,
    val profileId: String = "",
) {
    init {
        require(eventId.isNotBlank()) { "eventId must not be blank" }
        require(documentType.isNotBlank()) { "documentType must not be blank" }
        require(documentId.isNotBlank()) { "documentId must not be blank" }
        require(version >= 0) { "version must not be negative" }
        require(protocolVersion >= 1) { "protocolVersion must be positive: $protocolVersion" }
        require(profileId.isEmpty() || profileId.isNotBlank()) {
            "profileId must be blank or non-blank; the empty value is adapter-defined"
        }
    }
}

/**
 * Opaque pull cursor. Absence of a cursor is represented by null, not a blank value.
 *
 * A null cursor has two distinct meanings, and they never overlap:
 * - as the REQUEST cursor it means the adapter has no stored cursor for the scope,
 *   which is the adapter's authoritative initial position and never an error;
 * - as a page's `nextCursor` it means the page advances nothing. It never means
 *   "initial position" and never means "no stored cursor".
 */
@Serializable
public data class SyncCursor(
    val value: String,
) {
    init {
        require(value.isNotBlank()) { "cursor value must not be blank" }
    }
}

/**
 * One bounded pull page. [nextCursor] is used only after the page is safely committed.
 *
 * The valid combinations are: an empty terminal page (`hasMore == false`) with a null
 * or repeated cursor advances nothing; an empty page with an advancing cursor commits
 * that cursor; `hasMore == true` requires a non-null advancing cursor; a page with
 * events requires an advancing cursor regardless of `hasMore`. A null or repeated
 * cursor where the page claims more to come is a protocol error, not a no-op.
 */
@Serializable
public data class PullPage(
    val events: List<SyncEvent>,
    val nextCursor: SyncCursor?,
    val hasMore: Boolean,
)
