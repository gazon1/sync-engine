package io.github.gazon1.syncengine.engine

/**
 * The outcome of a scope-bound request to the coordinator.
 *
 * The distinction between [COALESCED] and [SCOPE_GONE] is the difference
 * between a request that joined the work of another caller - including an
 * outdated request that a newer request superseded - and a request that
 * observed that no scope is active anymore, so its work was dropped.
 */
internal enum class SyncCycleOutcome {
    /** The caller acquired the runner and executed the cycle. */
    RAN,

    /**
     * The caller was coalesced into the cycle of another caller, or a newer
     * request superseded it while it resolved the scope.
     */
    COALESCED,

    /** No scope is active anymore: the request was dropped. */
    SCOPE_GONE,
}
