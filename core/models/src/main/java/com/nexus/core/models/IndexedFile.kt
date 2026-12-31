package com.nexus.core.models

enum class MetadataField {
    DISPLAY_NAME,
    MIME_TYPE,
    SIZE,
    LAST_MODIFIED,
    CREATED,
    CAPABILITIES,
}

enum class IndexedFileLifecycleState {
    OBSERVED,
    CURRENT,
    STALE_CANDIDATE,
    INACCESSIBLE,
    SOURCE_REMOVED,
    CONFLICT,
    DELETED_CONFIRMED,
}

data class IndexItemMetadata(
    val displayName: String?,
    val mimeType: String?,
    val sizeBytes: Long?,
    val lastModifiedEpochMillis: Long?,
    val createdEpochMillis: Long?,
    val isDirectory: Boolean,
    val capabilities: FileCapabilities = FileCapabilities(),
    val unknownMetadataFields: Set<MetadataField> = emptySet(),
) {
    init {
        require(sizeBytes == null || sizeBytes >= 0)
        require(lastModifiedEpochMillis == null || lastModifiedEpochMillis >= 0)
        require(createdEpochMillis == null || createdEpochMillis >= 0)
    }
}

data class IndexedFile(
    val recordId: String,
    val identity: FileIdentity,
    val currentLocation: FileLocation?,
    val parentDirectory: DirectoryIdentity?,
    val parentRecordId: String? = null,
    val metadata: IndexItemMetadata,
    val lifecycleState: IndexedFileLifecycleState = IndexedFileLifecycleState.OBSERVED,
    val firstObservedAtEpochMillis: Long,
    val lastObservedAtEpochMillis: Long,
    val lastSessionId: String? = null,
    val lastSessionGeneration: Long = 0,
    val reconciliationSessionId: String? = null,
    val reconciliationGeneration: Long = 0,
    val reconciliationProofId: String? = null,
) {
    init {
        require(recordId.isNotBlank())
        require(firstObservedAtEpochMillis >= 0)
        require(lastObservedAtEpochMillis >= 0)
        require(lastSessionGeneration >= 0)
        require(reconciliationGeneration >= 0)
        currentLocation?.let { location ->
            require(location.providerId == identity.providerId)
            require(location.sourceId == identity.sourceId)
            require(location.volumeId == identity.volumeId)
        }
        parentDirectory?.let { parent ->
            require(parent.providerId == identity.providerId)
            require(parent.sourceId == identity.sourceId)
            require(parent.volumeId == identity.volumeId)
        }
    }
}
