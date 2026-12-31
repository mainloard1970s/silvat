package com.nexus.core.models

enum class IndexConflictReason {
    DUPLICATE_OBSERVATION,
    LOCATION_COLLISION,
    IDENTITY_MISMATCH,
    STALE_WRITE,
}

enum class IndexConflictState {
    OPEN,
    ACKNOWLEDGED,
}

data class IndexIdentityConflict(
    val conflictId: String,
    val sessionId: String,
    val generation: Long,
    val providerId: String,
    val sourceId: String,
    val observationId: String?,
    val existingRecordId: String?,
    val incomingIdentity: FileIdentity?,
    val incomingLocation: FileLocation?,
    val reason: IndexConflictReason,
    val createdAtEpochMillis: Long,
    val state: IndexConflictState = IndexConflictState.OPEN,
) {
    init {
        require(conflictId.isNotBlank())
        require(sessionId.isNotBlank())
        require(generation > 0)
        require(providerId.isNotBlank())
        require(sourceId.isNotBlank())
        require(createdAtEpochMillis >= 0)
    }
}
