package com.nexus.core.models

/**
 * Provider-independent metadata. Nullable fields mean "unknown", never a fabricated value.
 * Timestamps are UTC epoch milliseconds; [isDirectory] and [providerId] come from the handle
 * so they cannot disagree with the item identity.
 */
data class FileMetadata(
    val handle: FileHandle,
    val displayName: String?,
    val mimeType: String?,
    val sizeBytes: Long?,
    val lastModifiedEpochMillis: Long?,
    val createdEpochMillis: Long?,
    val capabilities: FileCapabilities = FileCapabilities(),
) {
    init {
        require(sizeBytes == null || sizeBytes >= 0) { "sizeBytes must be null or non-negative" }
    }

    val isDirectory: Boolean
        get() = handle.isDirectory

    val providerId: String
        get() = handle.providerId
}
