package com.nexus.core.models

enum class IndexSessionKind {
    INITIAL,
    INCREMENTAL,
}

enum class IndexSessionState {
    RUNNING,
    COMPLETED,
    PARTIALLY_COMPLETED,
    CANCELLED,
    FAILED,
    NEEDS_REVALIDATION,
}

enum class IndexFailureReason {
    PERMISSION_DENIED,
    PERMISSION_REVOKED,
    TEMPORARILY_UNAVAILABLE,
    PROVIDER_ERROR,
    INVALID_RESUME_STATE,
    REVALIDATION_REQUIRED,
    CANCELLED,
    UNKNOWN,
}

data class IndexProgress(
    val directoriesDiscovered: Int = 0,
    val directoriesCompleted: Int = 0,
    val directoriesFailed: Int = 0,
    val itemsObserved: Int = 0,
    val itemsNew: Int = 0,
    val itemsUpdated: Int = 0,
    val itemsStale: Int = 0,
    val itemsWithIncompleteMetadata: Int = 0,
    val identityConflicts: Int = 0,
) {
    init {
        require(directoriesDiscovered >= 0)
        require(directoriesCompleted >= 0)
        require(directoriesFailed >= 0)
        require(itemsObserved >= 0)
        require(itemsNew >= 0)
        require(itemsUpdated >= 0)
        require(itemsStale >= 0)
        require(itemsWithIncompleteMetadata >= 0)
        require(identityConflicts >= 0)
    }
}

data class IndexResumeState(
    val providerId: String,
    val sourceId: String,
    val sessionId: String,
    val generation: Long,
    val directory: DirectoryIdentity,
    val pageIndex: Int,
    val pageToken: String?,
    val tokenVersion: Int,
    val schemaVersions: IndexSchemaVersions,
) {
    init {
        require(providerId.isNotBlank())
        require(sourceId.isNotBlank())
        require(sessionId.isNotBlank())
        require(generation > 0)
        require(pageIndex >= 0)
        require(tokenVersion > 0)
        require(directory.resumeCompatible)
    }
}

data class IndexSessionOwnership(
    val fencingToken: Long,
    val ownerId: String?,
    val leaseExpiresAtEpochMillis: Long?,
) {
    init {
        require(fencingToken > 0)
        require(ownerId == null || ownerId.isNotBlank())
        require(leaseExpiresAtEpochMillis == null || leaseExpiresAtEpochMillis >= 0)
    }
}

data class IndexSession(
    val sessionId: String,
    val providerId: String,
    val sourceId: String,
    val generation: Long,
    val kind: IndexSessionKind,
    val state: IndexSessionState,
    val accessScope: CoverageAccessScope,
    val startedAtEpochMillis: Long,
    val completedAtEpochMillis: Long?,
    val updatedAtEpochMillis: Long,
    val currentDirectoryKey: String?,
    val resumeState: IndexResumeState?,
    val progress: IndexProgress,
    val cancelRequested: Boolean = false,
    val failureReason: IndexFailureReason? = null,
    val schemaVersions: IndexSchemaVersions = IndexSchemaVersions(),
    val ownership: IndexSessionOwnership? = null,
) {
    init {
        require(sessionId.isNotBlank())
        require(providerId.isNotBlank())
        require(sourceId.isNotBlank())
        require(generation > 0)
        require(startedAtEpochMillis >= 0)
        require(updatedAtEpochMillis >= 0)
        require(completedAtEpochMillis == null || completedAtEpochMillis >= 0)
        require(state != IndexSessionState.RUNNING || completedAtEpochMillis == null)
        require(state == IndexSessionState.RUNNING || failureReason != null || state == IndexSessionState.COMPLETED || state == IndexSessionState.PARTIALLY_COMPLETED)
    }
}
