package com.nexus.core.models

enum class DirectoryScanState {
    NOT_SCANNED,
    SCANNING,
    FULLY_SCANNED,
    PARTIALLY_SCANNED,
    TEMPORARILY_INACCESSIBLE,
    PERMISSION_REVOKED,
    FAILED,
    NEEDS_REVALIDATION,
}

enum class DirectoryEnumerationQuality {
    IN_PROGRESS,
    COMPLETE_FLOW,
    INTERRUPTED,
    MUTATION_RISK,
    PERMISSION_LIMITED,
    FAILED,
    UNKNOWN,
}

data class DirectoryIndexState(
    val directory: DirectoryIdentity,
    val sessionId: String?,
    val generation: Long,
    val state: DirectoryScanState,
    val lastPageIndex: Int = -1,
    val nextPageToken: String? = null,
    val tokenVersion: Int = 1,
    val enumerationQuality: DirectoryEnumerationQuality = DirectoryEnumerationQuality.UNKNOWN,
    val failureReason: IndexFailureReason? = null,
    val updatedAtEpochMillis: Long,
    val completedAtEpochMillis: Long? = null,
    val reconciledAtEpochMillis: Long? = null,
    val schemaVersions: IndexSchemaVersions = IndexSchemaVersions(),
) {
    init {
        require(generation >= 0)
        require(lastPageIndex >= -1)
        require(tokenVersion > 0)
        require(updatedAtEpochMillis >= 0)
        require(completedAtEpochMillis == null || completedAtEpochMillis >= 0)
        require(reconciledAtEpochMillis == null || reconciledAtEpochMillis >= 0)
        require(directory.schemaVersion == schemaVersions.directory)
    }
}
