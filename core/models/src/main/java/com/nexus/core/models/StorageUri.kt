package com.nexus.core.models

/**
 * Opaque provider URI. It may represent a content URI or another provider-specific URI,
 * but it is never a raw filesystem path and has no Android type dependency.
 */
@JvmInline
value class StorageUri(val value: String) {
    init {
        require(value.isNotBlank()) { "Storage URI must not be blank" }
    }

    override fun toString(): String = value
}
