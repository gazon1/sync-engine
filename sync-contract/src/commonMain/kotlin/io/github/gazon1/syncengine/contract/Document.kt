package io.github.gazon1.syncengine.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A generic document carried by the sync protocol. [documentType] is a stable
 * string key; the consumer owns the mapping to application models and the
 * known/writable field lists via [DocumentDescriptor].
 */
@Serializable
public data class SyncDocument(
    /** The stable document-type key; the consumer owns the mapping to its model. */
    val documentType: String,
    /** The stable document id. */
    val documentId: String,
    /**
     * The fields of the document. A missing key means the field is absent; an
     * explicit [SyncValue.Null] is a null value.
     */
    val fields: Map<String, SyncValue>,
) {
    init {
        require(documentType.isNotBlank()) { "documentType must not be blank" }
        require(documentId.isNotBlank()) { "documentId must not be blank" }
        require(fields.keys.all { it.isNotBlank() }) { "document field names must not be blank" }
    }
}

/** Consumer-provided descriptor for a document type. */
@Serializable
public data class DocumentDescriptor(
    /** The document-type key the descriptor describes. */
    val documentType: String,
    /**
     * The fields the consumer knows for this document type. An event that
     * carries another field is not rejected because of it alone.
     */
    val knownFields: Set<String>,
    /**
     * The fields the consumer may write. The engine uses this to decide which
     * operations of an outbound patch are allowed.
     */
    val writableFields: Set<String>,
) {
    init {
        require(documentType.isNotBlank()) { "documentType must not be blank" }
        require(knownFields.all { it.isNotBlank() }) { "known field names must not be blank" }
        require(writableFields.all { it.isNotBlank() }) { "writable field names must not be blank" }
    }
}

/**
 * Recursive, lossless value algebra.
 *
 * A missing map key means the field is absent; [SyncValue.Null] is an explicit
 * null value. [Number.raw] preserves the exact decimal text and is never
 * round-tripped through a floating-point type.
 */
@Serializable
public sealed interface SyncValue {
    /**
     * An explicit null value. A missing map key means the field is absent,
     * which is a different thing: the two are never conflated.
     */
    @Serializable
    @SerialName("null")
    public data object Null : SyncValue

    /** A text value. [value] is never null; an absent field is a missing key. */
    @Serializable
    @SerialName("text")
    public data class Text(
        /** The text itself. */
        val value: String,
    ) : SyncValue

    /** A boolean value. */
    @Serializable
    @SerialName("boolean")
    public data class BooleanValue(
        /** The boolean itself. */
        val value: Boolean,
    ) : SyncValue

    /**
     * A number carried as canonical decimal text. [raw] keeps the exact text
     * the server sent: it is never parsed, normalized or round-tripped
     * through a floating-point type, so a consumer that needs a numeric type
     * converts it on its own terms.
     */
    @Serializable
    @SerialName("number")
    public data class Number(
        /** The exact decimal text of the number. */
        val raw: String,
    ) : SyncValue {
        init {
            require(isCanonicalDecimal(raw)) {
                "Number.raw must be canonical decimal text, got: $raw"
            }
        }
    }

    /**
     * An ordered list of values. The order is part of the value: an array is
     * not a set.
     */
    @Serializable
    @SerialName("array")
    public data class ArrayValue(
        /** The values of the array, in order. */
        val values: List<SyncValue>,
    ) : SyncValue

    /**
     * A map of field names to values. A missing key means the field is
     * absent; the values themselves may carry an explicit [SyncValue.Null].
     */
    @Serializable
    @SerialName("object")
    public data class ObjectValue(
        /** The fields of the object. */
        val fields: Map<String, SyncValue>,
    ) : SyncValue {
        init {
            require(fields.keys.all { it.isNotBlank() }) { "object field names must not be blank" }
        }
    }
}

/**
 * Distinct protocol field operations. SET/UNSET/APPEND/REMOVE are never
 * collapsed into nullable values: an explicit null is
 * `Set(field, SyncValue.Null)`, while a missing field is simply no operation.
 */
@Serializable
public sealed interface PatchOperation {
    /**
     * The field the operation applies to. The name is the stable protocol
     * key; the consumer maps it to its own model.
     */
    public val field: String

    /**
     * Sets the field to [value]. A [SyncValue.Null] sets an explicit null
     * value; it is not the same as an unset field.
     */
    @Serializable
    @SerialName("Set")
    public data class Set(
        override val field: String,
        /** The value the field is set to. */
        val value: SyncValue,
    ) : PatchOperation {
        init {
            require(field.isNotBlank()) { "patch operation field must not be blank" }
        }
    }

    /** Removes the field, so the field is absent afterwards. */
    @Serializable
    @SerialName("Unset")
    public data class Unset(
        override val field: String,
    ) : PatchOperation {
        init {
            require(field.isNotBlank()) { "patch operation field must not be blank" }
        }
    }

    /**
     * Appends [values] to the field, keeping the existing values. The
     * consumer decides how the field is stored; the operation only states
     * the intent.
     */
    @Serializable
    @SerialName("Append")
    public data class Append(
        override val field: String,
        /** The values that are appended to the field. */
        val values: List<SyncValue>,
    ) : PatchOperation {
        init {
            require(field.isNotBlank()) { "patch operation field must not be blank" }
        }
    }

    /**
     * Removes [values] from the field. The operation states the intent; the
     * consumer decides what a missing value means.
     */
    @Serializable
    @SerialName("Remove")
    public data class Remove(
        override val field: String,
        /** The values that are removed from the field. */
        val values: List<SyncValue>,
    ) : PatchOperation {
        init {
            require(field.isNotBlank()) { "patch operation field must not be blank" }
        }
    }
}

private val CANONICAL_DECIMAL: Regex =
    Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")

/**
 * Validates canonical decimal text without converting it. The whole string must
 * match `-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?`: optional minus
 * sign only, integer part either a single `0` or a non-zero digit followed by
 * digits, optional fraction with at least one digit, and optional exponent
 * `e`/`E` with optional sign and at least one digit. No leading/trailing
 * whitespace, plus sign, leading-zero integer, bare dot, underscore, non-finite
 * text or trailing junk is accepted. The raw text is preserved exactly and is
 * never parsed or normalized through Double/Float/BigDecimal/BigInteger.
 */
private fun isCanonicalDecimal(raw: String): Boolean =
    raw.isNotBlank() && CANONICAL_DECIMAL.matches(raw)
