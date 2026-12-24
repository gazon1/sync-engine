package io.github.gazon1.syncengine.engine

import io.github.gazon1.syncengine.contract.PatchOperation
import io.github.gazon1.syncengine.contract.SyncValue

/**
 * Generic, app-neutral patch/diff and coalescing policy.
 *
 * This carries only the recursive [SyncValue] algebra and whole-field
 * SET/UNSET/APPEND/REMOVE operations. Sing's DocType registry, field allowlists,
 * app models and per-type merge policies stay in the consuming application.
 */
public object SyncPatchBuilder {
    /**
     * Diffs [current] field values against the last [confirmed] shadow fields.
     *
     * - A field present in [current] whose value differs from [confirmed] (including
     *   an explicit [SyncValue.Null]) produces a SET.
     * - A field present in [confirmed] but absent from [current] produces an UNSET.
     * - An unchanged field produces no operation.
     *
     * Absence of a key means missing; explicit null is a SET to Null.
     */
    public fun diffOperations(
        current: Map<String, SyncValue>,
        confirmed: Map<String, SyncValue>,
    ): List<PatchOperation> {
        val operations = mutableListOf<PatchOperation>()

        for ((field, value) in current) {
            if (confirmed[field] != value) {
                operations += PatchOperation.Set(field, value)
            }
        }

        for (field in confirmed.keys) {
            if (field !in current) {
                operations += PatchOperation.Unset(field)
            }
        }

        return operations
    }

    /**
     * Coalesces pending [existing] operations with [incoming] operations for the
     * same document. Replacing operations ([PatchOperation.Set] and
     * [PatchOperation.Unset]) supersede earlier operations for the same field,
     * while [PatchOperation.Append] and [PatchOperation.Remove] are preserved in
     * order. Field order follows first appearance.
     *
     * This is only valid for work in the same scope and document identity, and only
     * while the in-flight guard is preserved by the caller/storage: an already-sent
     * in-flight marker must not be overwritten by coalescing.
     */
    public fun coalesceOperations(
        existing: List<PatchOperation>,
        incoming: List<PatchOperation>,
    ): List<PatchOperation> {
        val byField = LinkedHashMap<String, MutableList<PatchOperation>>()
        for (op in existing + incoming) {
            val operations = byField.getOrPut(op.field) { mutableListOf() }
            when (op) {
                is PatchOperation.Set,
                is PatchOperation.Unset,
                -> {
                    operations.clear()
                    operations += op
                }

                is PatchOperation.Append,
                is PatchOperation.Remove,
                -> {
                    operations += op
                }
            }
        }
        return byField.values.flatten()
    }

    /**
     * Returns true when [existing] and [incoming] operations can be merged: they
     * target the same document type and id. Scope matching is enforced by the
     * caller grouping records by scope.
     */
    public fun sameDocument(
        existingType: String,
        existingId: String,
        incomingType: String,
        incomingId: String,
    ): Boolean = existingType == incomingType && existingId == incomingId
}
