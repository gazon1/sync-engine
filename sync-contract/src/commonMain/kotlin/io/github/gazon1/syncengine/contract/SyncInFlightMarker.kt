package io.github.gazon1.syncengine.contract

/**
 * The exact in-flight marker that one claimed patch is expected to carry.
 *
 * [value] must equal `SyncShadowRecord.inFlightPatchId` of the shadow that owns the
 * claimed patch for a settlement to match. The engine submits the claimed patch id as
 * that marker, because that is the marker Sing's guarded shadow update compares
 * (`in_flight_patch_id = :patchId`); an adapter that stores a different marker text
 * must hand the engine the marker it actually stores.
 *
 * The named type exists because both the patch id and the marker are strings that
 * answer different questions: the settlement map key answers "which operation is
 * this?", the marker answers "which marker must the shadow carry?". A
 * `Map<String, String>` cannot state that difference, and a swapped key/value pair
 * settles the wrong shadow.
 */
public data class SyncInFlightMarker(
    val value: String,
) {
    init {
        require(value.isNotBlank()) { "in-flight marker must not be blank" }
    }
}
