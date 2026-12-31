package com.nexus.core.models

const val STORAGE_SOURCE_DESCRIPTOR_SCHEMA_VERSION: Int = 2

enum class StorageSourceKind {
    TREE,
    DOCUMENT,
    COLLECTION,
}

enum class StorageSourceAccessState {
    ACCESSIBLE,
    TEMPORARILY_UNAVAILABLE,
    PERMISSION_DENIED,
    PERMISSION_REVOKED,
    REAUTHORIZATION_REQUIRED,
    UNSUPPORTED,
    UNKNOWN,
}

data class StorageSourceDescriptor(
    val sourceId: String,
    val providerId: String,
    val kind: StorageSourceKind,
    val category: String? = null,
    val volumeId: String? = null,
    val displayName: String? = null,
    val registeredAtEpochMillis: Long? = null,
    val lastSuccessfulAccessCheckEpochMillis: Long? = null,
    val lastAccessState: StorageSourceAccessState = StorageSourceAccessState.UNKNOWN,
    val enabled: Boolean = true,
    val removalPending: Boolean = false,
    val schemaVersion: Int = STORAGE_SOURCE_DESCRIPTOR_SCHEMA_VERSION,
) {
    init {
        require(sourceId.isNotBlank()) { "sourceId must not be blank" }
        require(providerId.isNotBlank()) { "providerId must not be blank" }
        require(category == null || category.isNotBlank()) { "category must be null or non-blank" }
        require(volumeId == null || volumeId.isNotBlank()) { "volumeId must be null or non-blank" }
        require(displayName == null || displayName.isNotBlank()) { "displayName must be null or non-blank" }
        require(registeredAtEpochMillis == null || registeredAtEpochMillis >= 0) {
            "registeredAtEpochMillis must be null or non-negative"
        }
        require(
            lastSuccessfulAccessCheckEpochMillis == null ||
                lastSuccessfulAccessCheckEpochMillis >= 0,
        ) {
            "lastSuccessfulAccessCheckEpochMillis must be null or non-negative"
        }
        require(schemaVersion > 0) { "schemaVersion must be positive" }
        require(!removalPending || !enabled) { "A removal-pending source must be disabled" }
    }
}
