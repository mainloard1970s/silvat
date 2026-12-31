package com.nexus.core.storageapi

import com.nexus.core.models.CoverageAccessScope
import com.nexus.core.models.DirectoryIdentity
import com.nexus.core.models.DirectoryIdentityKind
import com.nexus.core.models.IndexObservation
import com.nexus.core.models.IndexSession
import com.nexus.core.models.IndexSessionOwnership
import com.nexus.core.models.StorageSourceAccessState

const val DEFAULT_INDEX_LEASE_DURATION_MILLIS: Long = 60_000L
const val DEFAULT_INDEX_PAGE_SIZE: Int = 100
const val CANONICAL_METADATA_PAGE_SERIALIZATION_VERSION: Int = 2
const val LEGACY_CANONICAL_METADATA_PAGE_SERIALIZATION_VERSION: Int = 1
val CONSISTENCY_CLASSES = setOf(
    "SNAPSHOT_GUARANTEED",
    "OFFSET_UNVERIFIED",
    "MUTATION_DETECTED",
    "UNKNOWN",
)

data class IndexWriteOwnership(
    val sessionFencingToken: Long,
    val ownerId: String,
    val claimFencingToken: Long? = null,
    val attemptId: String? = null,
    val accessRevision: Long? = null,
) {
    init {
        require(sessionFencingToken > 0)
        require(ownerId.isNotBlank())
        require(claimFencingToken == null || claimFencingToken > 0)
        require(attemptId == null || attemptId.isNotBlank())
        require(accessRevision == null || accessRevision >= 0)
    }
}

data class DirectoryWorkClaim(
    val workId: String,
    val claimFencingToken: Long,
    val attemptId: String?,
    val accessRevision: Long,
    val enumerationId: String,
)

data class IndexPageAttempt(
    val attemptId: String,
    val sessionId: String,
    val generation: Long,
    val workId: String,
    val directoryKey: String,
    val enumerationId: String,
    val pageIndex: Int,
    val inputToken: String?,
    val inputTokenVersion: Int,
    val pageSize: Int,
    val state: String,
    val sessionFencingToken: Long,
    val claimFencingToken: Long,
    val accessRevision: Long,
    val payloadHash: String,
    val canonicalSerializationVersion: Int,
    val directoryIdentityKind: DirectoryIdentityKind? = null,
    val providerDirectoryId: String? = null,
    val volumeId: String? = null,
    val directorySchemaVersion: Int? = null,
)

/**
 * Persists provider-inspected access evidence; it is not proof of live Android authorization.
 * Provider inspection occurs outside SQLite, and Android permission state can change before the
 * database commit (the time-of-check/time-of-use boundary).
 */
data class RefreshAccessSnapshotRequest(
    val sessionId: String,
    val expectedOwnership: IndexSessionOwnership,
    val accessState: StorageSourceAccessState,
    val coverageGranted: Boolean,
    val coverageRootDirectoryKey: String?,
    val coverageRequestedScope: CoverageAccessScope,
    val expectedAccessRevision: Long? = null,
)

data class ClaimDirectoryRequest(
    val sessionId: String,
    val generation: Long,
    val directory: DirectoryIdentity,
    val ownership: IndexWriteOwnership,
    val leaseDurationMillis: Long = DEFAULT_INDEX_LEASE_DURATION_MILLIS,
) {
    init {
        require(leaseDurationMillis > 0)
    }
}

data class CreatePageAttemptRequest(
    val sessionId: String,
    val generation: Long,
    val workId: String,
    val directory: DirectoryIdentity,
    val enumerationId: String,
    val pageIndex: Int,
    val inputToken: String?,
    val inputTokenVersion: Int,
    val pageSize: Int,
    val ownership: IndexWriteOwnership,
    val observations: List<IndexObservation> = emptyList(),
    val nextPageToken: String? = null,
) {
    init {
        require(pageIndex >= 0)
        require(inputTokenVersion > 0)
        require(pageSize > 0)
        require(enumerationId.isNotBlank())
    }
}

data class ReceivePageAttemptRequest(
    val attemptId: String,
    val ownership: IndexWriteOwnership,
)

data class ClassifyDiscoveryRequest(
    val discoveryId: String,
    val eventKey: String,
    val disposition: String,
    val ownership: IndexWriteOwnership,
)

data class StartNewGenerationFallbackRequest(
    val oldSessionId: String,
    val start: StartIndexSessionRequest,
)

data class AcknowledgeIndexConflictRequest(
    val conflictId: String,
    val ownership: IndexWriteOwnership,
) {
    init {
        require(conflictId.isNotBlank())
    }
}

interface Schema4FileIndexRepository {
    suspend fun refreshAccessSnapshot(request: RefreshAccessSnapshotRequest): IndexSession

    suspend fun claimDirectory(request: ClaimDirectoryRequest): DirectoryWorkClaim

    suspend fun createPageAttempt(request: CreatePageAttemptRequest): IndexPageAttempt

    suspend fun receivePageAttempt(request: ReceivePageAttemptRequest): IndexPageAttempt

    suspend fun classifyDiscovery(request: ClassifyDiscoveryRequest): Unit

    suspend fun acknowledgeIdentityConflict(
        request: AcknowledgeIndexConflictRequest,
    ): com.nexus.core.models.IndexIdentityConflict

    suspend fun startNewGenerationFallback(
        request: StartNewGenerationFallbackRequest,
    ): IndexSession

    suspend fun reconcileSession(
        completion: CompleteIndexSessionRequest,
    ): IndexSessionCompletionResult
}
