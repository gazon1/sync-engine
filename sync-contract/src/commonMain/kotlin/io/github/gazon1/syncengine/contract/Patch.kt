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

/** A remote event applied in server order during pull. */
@Serializable
public data class SyncEvent(
    val eventId: String,
    val documentType: String,
    val documentId: String,
    val version: Long,
    val timestamp: HlcTimestamp,
    val operations: List<PatchOperation>,
) {
    init {
        require(eventId.isNotBlank()) { "eventId must not be blank" }
        require(documentType.isNotBlank()) { "documentType must not be blank" }
        require(documentId.isNotBlank()) { "documentId must not be blank" }
        require(version >= 0) { "version must not be negative" }
    }
}

/** Opaque pull cursor. Absence of a cursor is represented by null, not a blank value. */
@Serializable
public data class SyncCursor(
    val value: String,
) {
    init {
        require(value.isNotBlank()) { "cursor value must not be blank" }
    }
}

/** One bounded pull page. [nextCursor] is used only after the page is safely committed. */
@Serializable
public data class PullPage(
    val events: List<SyncEvent>,
    val nextCursor: SyncCursor?,
    val hasMore: Boolean,
)
