package io.github.gazon1.syncengine.contract

/**
 * The exact in-flight marker that one claimed patch is expected to carry.
 *
 * The marker of a claimed patch IS that patch's id: the engine builds it as
 * `SyncInFlightMarker(patchId)`, because that is the marker Sing's guarded shadow
 * update compares (`in_flight_patch_id = :patchId`). The adapter stores the claimed
 * patch id in `SyncShadowRecord.inFlightPatchId`, and the settlement compares exactly
 * those two values.
 *
 * The type is public and publicly constructible, so the type itself does not
 * guarantee that a value equals an operation id; that guarantee belongs to the
 * engine's construction of the expected marker. A caller that builds its own
 * `SyncInFlightMarker` must compare it against the actual
 * `SyncShadowRecord.inFlightPatchId` and must not treat an arbitrary value as
 * trusted.
 *
 * [value] must therefore equal `SyncShadowRecord.inFlightPatchId` of the shadow that
 * owns the claimed patch for a settlement to match. A missing shadow, a missing marker
 * or a marker that differs from the stored one is not a match: that outcome is skipped
 * without changing shadow, outbox, attempt, retry or dead-letter state, so an older
 * response can neither confirm nor clear a newer in-flight patch.
 *
 * The named type exists because the operation identity and the marker are different
 * concepts, even though the marker text is the patch id: the settlement map key
 * answers "which operation is this?", the marker answers "which marker must the
 * shadow carry?". A `Map<String, String>` cannot state that difference, and a swapped
 * key/value pair settles the wrong shadow.
 */
public data class SyncInFlightMarker(
    /**
     * The marker text the shadow of the claimed patch has to carry. For a
     * claimed patch it is the patch id; the settlement compares it against the
     * stored `SyncShadowRecord.inFlightPatchId` instead of trusting it.
     */
    val value: String,
) {
    init {
        require(value.isNotBlank()) { "in-flight marker must not be blank" }
    }
}
