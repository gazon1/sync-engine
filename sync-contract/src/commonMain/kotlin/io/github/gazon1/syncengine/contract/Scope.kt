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
    /**
     * The local owner the data belongs to. It is partitioning metadata and
     * never an authorization credential: the server identity comes from the
     * authenticated session of the transport.
     */
    val ownerId: String,
    /**
     * The profile within the owner. The empty string denotes the account-wide
     * scope; the adapter decides what that empty profile means.
     */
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
    /**
     * The stable id of this node in the HLC. The library never generates one:
     * the consumer owns the identity and persists it.
     */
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
 *
 * The lease is not a constructible authorization token: the contract exposes
 * no factory, builder or constructor that derives a lease from a [SyncScope],
 * an owner id or any other local value, and the engine never mints one. The
 * consumer adapter mints the token from its own session/incarnation state and
 * is the only party that can decide whether it is still live. A lease must
 * therefore not be derivable from, or reversible into, a scope identity.
 *
 * Validation is a comparison against the adapter's current live token for the
 * scope, never an inspection of the token contents. A lease that compares
 * unequal to the live token is stale: the engine stops that cycle and the
 * adapter must reject the mutation without changing any state.
 */
public interface SyncScopeLease
