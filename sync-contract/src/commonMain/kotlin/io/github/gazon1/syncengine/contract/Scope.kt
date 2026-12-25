package io.github.gazon1.syncengine.contract

import kotlinx.serialization.Serializable

/**
 * A local persistence partition. This is not an authorization credential: the
 * server identity always comes from the authenticated transport session.
 *
 * [profileId] may be the empty string to denote the account-wide scope. The
 * meaning of that empty profile is resolved by the consuming adapter, not by
 * the engine.
 */
@Serializable
public data class SyncScope(
    val ownerId: String,
    val profileId: String,
) {
    init {
        require(ownerId.isNotBlank()) { "ownerId must not be blank" }
        require(profileId.isEmpty() || profileId.isNotBlank()) {
            "profileId must not be blank; an empty string denotes the account scope"
        }
    }
}

/** Stable consumer-provided HLC node identity. The library never generates one. */
@Serializable
public data class SyncIdentity(
    val nodeId: String,
) {
    init {
        require(nodeId.isNotBlank()) { "nodeId must not be blank" }
    }
}

/**
 * Opaque incarnation/liveness token minted by the consuming adapter. It is
 * carried unchanged through push, pull, event application, storage mutations
 * and cursor commit so stale cycles after scope deletion/recreation or account
 * switch cannot mutate or advance a recreated scope. The same captured lease is
 * used for event application and cursor commit, and for all scopes included in
 * one push cycle.
 *
 * Equality is value-based over the immutable incarnation token: repeated
 * representations of the same token must compare equal, while tokens for
 * different incarnations must compare unequal. Callers must not rely on
 * reference identity. The library never inspects the token contents, and the
 * lease is not an authorization credential.
 */
public interface SyncScopeLease
