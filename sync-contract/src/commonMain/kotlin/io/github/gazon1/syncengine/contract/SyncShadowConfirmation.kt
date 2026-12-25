package io.github.gazon1.syncengine.contract

import kotlinx.serialization.Serializable

/**
 * The state the server holds for one document, as a pulled event established it.
 *
 * The confirmation is the input of the storage operation that keeps the
 * confirmed shadow state current after an inbound apply. It is lossless and
 * technology-neutral: the document identity, the version the server holds and
 * the field state the server holds. Nothing else is carried, and in particular
 * no encoding of the document is: the fields are the document.
 *
 * The confirmation carries no scope. The scope of a shadow is the scope its
 * document belongs to, and a consumer maps a document type to that scope (an
 * account-scoped document belongs to the account, not to the profile the pull
 * happens to work in). That mapping belongs to the adapter, so the engine
 * passes the scope of the pull and the document identity and lets the adapter
 * decide where the confirmed state is kept.
 */
@Serializable
public data class SyncShadowConfirmation(
    /** The stable document-type key of the confirmed document. */
    val documentType: String,
    /** The stable document id of the confirmed document. */
    val documentId: String,
    /** The version the server holds for the document. */
    val confirmedVersion: Long,
    /** The field state the server holds for the document. */
    val confirmedFields: Map<String, SyncValue>,
) {
    init {
        require(documentType.isNotBlank()) { "documentType must not be blank" }
        require(documentId.isNotBlank()) { "documentId must not be blank" }
        require(confirmedVersion >= 0) { "confirmedVersion must not be negative" }
        require(confirmedFields.keys.all { it.isNotBlank() }) {
            "confirmed field names must not be blank"
        }
    }
}

/**
 * What the storage did with a pull confirmation.
 *
 * The three answers are distinct because they mean three different things to
 * the pull: the confirmed state follows the server, the confirmed state was
 * already newer than the pulled event, or the scope is gone and nothing may be
 * written at all.
 */
public sealed interface SyncShadowConfirmationOutcome {
    /**
     * The confirmed state of the shadow now holds the confirmed state of the
     * confirmation. The shadow was inserted when it did not exist yet: a
     * document this device never pushed has no shadow until the server holds
     * it.
     */
    public data object Confirmed : SyncShadowConfirmationOutcome

    /**
     * The shadow already held a newer confirmed version, so the confirmation
     * was stale and nothing was written. An old pull must not overwrite a
     * newer confirmed state.
     */
    public data object Superseded : SyncShadowConfirmationOutcome

    /**
     * The scope of the confirmation is gone: it was deleted or recreated while
     * the pull was running. Nothing was written, and the pull has to stop.
     */
    public data object ScopeGone : SyncShadowConfirmationOutcome
}
