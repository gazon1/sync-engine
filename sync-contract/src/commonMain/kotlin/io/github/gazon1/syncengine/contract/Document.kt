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
    val documentType: String,
    val documentId: String,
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
    val documentType: String,
    val knownFields: Set<String>,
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
    @Serializable
    @SerialName("null")
    public data object Null : SyncValue

    @Serializable
    @SerialName("text")
    public data class Text(
        val value: String,
    ) : SyncValue

    @Serializable
    @SerialName("boolean")
    public data class BooleanValue(
        val value: Boolean,
    ) : SyncValue

    @Serializable
    @SerialName("number")
    public data class Number(
        val raw: String,
    ) : SyncValue {
        init {
            require(isCanonicalDecimal(raw)) {
                "Number.raw must be canonical decimal text, got: $raw"
            }
        }
    }

    @Serializable
    @SerialName("array")
    public data class ArrayValue(
        val values: List<SyncValue>,
    ) : SyncValue

    @Serializable
    @SerialName("object")
    public data class ObjectValue(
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
    public val field: String

    @Serializable
    @SerialName("Set")
    public data class Set(
        override val field: String,
        val value: SyncValue,
    ) : PatchOperation {
        init {
            require(field.isNotBlank()) { "patch operation field must not be blank" }
        }
    }

    @Serializable
    @SerialName("Unset")
    public data class Unset(
        override val field: String,
    ) : PatchOperation {
        init {
            require(field.isNotBlank()) { "patch operation field must not be blank" }
        }
    }

    @Serializable
    @SerialName("Append")
    public data class Append(
        override val field: String,
        val values: List<SyncValue>,
    ) : PatchOperation {
        init {
            require(field.isNotBlank()) { "patch operation field must not be blank" }
        }
    }

    @Serializable
    @SerialName("Remove")
    public data class Remove(
        override val field: String,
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
