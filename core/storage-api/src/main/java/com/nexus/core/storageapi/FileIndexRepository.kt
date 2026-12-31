package com.nexus.core.storageapi

import com.nexus.core.models.CoverageAccessScope
import com.nexus.core.models.DirectoryEnumerationQuality
import com.nexus.core.models.DirectoryIdentity
import com.nexus.core.models.DirectoryIndexState
import com.nexus.core.models.IndexCoverage
import com.nexus.core.models.IndexedFile
import com.nexus.core.models.IndexIdentityConflict
import com.nexus.core.models.IndexFailureReason
import com.nexus.core.models.IndexObservation
import com.nexus.core.models.IndexResumeState
import com.nexus.core.models.IndexSessionOwnership
import com.nexus.core.models.IndexSchemaVersions
import com.nexus.core.models.IndexSession
import com.nexus.core.models.IndexSessionKind

interface FileIndexRepository {
    suspend fun startSession(request: StartIndexSessionRequest): IndexSession

    suspend fun resumeSession(request: ResumeIndexSessionRequest): IndexSession

    suspend fun registerDirectory(request: RegisterDirectoryRequest): DirectoryIndexState

    suspend fun commitPage(commit: IndexPageCommit): IndexPageCommitResult

    suspend fun completeDirectory(completion: DirectoryCompletion): DirectoryIndexState

    suspend fun completeSession(
        completion: CompleteIndexSessionRequest,
    ): IndexSessionCompletionResult

    suspend fun cancelSession(request: CancelIndexSessionRequest): IndexSession

    suspend fun failSession(request: FailIndexSessionRequest): IndexSession

    suspend fun findSession(sessionId: String): IndexSession?

    suspend fun findDirectoryState(
        providerId: String,
        sourceId: String,
        directoryKey: String,
    ): DirectoryIndexState?

    suspend fun findIndexedFile(recordId: String): IndexedFile?

    suspend fun identityConflicts(providerId: String, sourceId: String): List<IndexIdentityConflict>

    suspend fun coverage(providerId: String, sourceId: String): IndexCoverage
}

data class StartIndexSessionRequest(
    val providerId: String,
    val sourceId: String,
    val kind: IndexSessionKind = IndexSessionKind.INCREMENTAL,
    val accessScope: CoverageAccessScope = CoverageAccessScope.UNKNOWN,
    val rootDirectory: DirectoryIdentity? = null,
    val schemaVersions: IndexSchemaVersions = IndexSchemaVersions(),
    val ownerId: String? = null,
    val leaseDurationMillis: Long = DEFAULT_INDEX_LEASE_DURATION_MILLIS,
) {
    init {
        require(providerId.isNotBlank())
        require(sourceId.isNotBlank())
        require(ownerId == null || ownerId.isNotBlank())
        require(leaseDurationMillis > 0)
        rootDirectory?.let { directory ->
            require(directory.providerId == providerId)
            require(directory.sourceId == sourceId)
            require(directory.resumeCompatible)
        }
    }
}

data class ResumeIndexSessionRequest(
    val sessionId: String,
    val accessRevalidated: Boolean = false,
    val resumeState: IndexResumeState? = null,
    val expectedOwnership: IndexSessionOwnership? = null,
) {
    init {
        require(sessionId.isNotBlank())
    }
}

data class RegisterDirectoryRequest(
    val sessionId: String,
    val generation: Long,
    val directory: DirectoryIdentity,
    val ownership: IndexWriteOwnership? = null,
) {
    init {
        require(sessionId.isNotBlank())
        require(generation > 0)
        require(directory.resumeCompatible)
    }
}

data class IndexPageCommit(
    val commitId: String,
    val sessionId: String,
    val generation: Long,
    val directory: DirectoryIdentity,
    val pageIndex: Int,
    val observations: List<IndexObservation>,
    val pageToken: String?,
    val nextPageToken: String?,
    val tokenVersion: Int,
    val schemaVersions: IndexSchemaVersions = IndexSchemaVersions(),
    val pageSize: Int = DEFAULT_INDEX_PAGE_SIZE,
    val ownership: IndexWriteOwnership? = null,
) {
    init {
        require(commitId.isNotBlank())
        require(sessionId.isNotBlank())
        require(generation > 0)
        require(pageIndex >= 0)
        require(tokenVersion > 0)
        require(pageSize > 0)
        require(directory.resumeCompatible)
        require(observations.map { it.rowIndex }.distinct().size == observations.size)
        observations.forEach { observation ->
            require(observation.parentDirectory.directoryKey == directory.directoryKey)
        }
    }
}

data class DirectoryCompletion(
    val sessionId: String,
    val generation: Long,
    val directory: DirectoryIdentity,
    val pageIndex: Int,
    val enumerationQuality: DirectoryEnumerationQuality,
    val mutationObserved: Boolean = false,
    val failureReason: IndexFailureReason? = null,
    val ownership: IndexWriteOwnership? = null,
    val consistencyClass: String = "OFFSET_UNVERIFIED",
    val reconciliationEligible: Boolean = false,
) {
    init {
        require(sessionId.isNotBlank())
        require(generation > 0)
        require(pageIndex >= 0)
        require(directory.resumeCompatible)
        require(consistencyClass in CONSISTENCY_CLASSES)
        require(!reconciliationEligible || consistencyClass == "SNAPSHOT_GUARANTEED")
    }
}

data class CompleteIndexSessionRequest(
    val sessionId: String,
    val generation: Long,
    val ownership: IndexWriteOwnership? = null,
    val reconciliationProofId: String? = null,
) {
    init {
        require(sessionId.isNotBlank())
        require(generation > 0)
    }
}

data class CancelIndexSessionRequest(
    val sessionId: String,
    val generation: Long,
    val ownership: IndexWriteOwnership? = null,
) {
    init {
        require(sessionId.isNotBlank())
        require(generation > 0)
    }
}

data class FailIndexSessionRequest(
    val sessionId: String,
    val generation: Long,
    val reason: IndexFailureReason,
    val ownership: IndexWriteOwnership? = null,
) {
    init {
        require(sessionId.isNotBlank())
        require(generation > 0)
    }
}

data class IndexPageCommitResult(
    val session: IndexSession,
    val directoryState: DirectoryIndexState,
    val inserted: Int,
    val updated: Int,
    val conflicts: Int,
    val ownership: IndexWriteOwnership? = null,
)

data class IndexSessionCompletionResult(
    val session: IndexSession,
    val reconciled: Boolean,
    val staleCandidates: Int,
    val reconciliationProofId: String? = null,
)

sealed class FileIndexException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause) {
    class ActiveSessionExists(
        val providerId: String,
        val sourceId: String,
    ) : FileIndexException("An active index session already exists for this source")

    class StaleSession(val sessionId: String) :
        FileIndexException("The index session is stale or is no longer active")

    class IncompatibleResume(reason: String) : FileIndexException("Incompatible index resume: $reason")

    class IdentityConflict(reason: String) : FileIndexException("Index identity conflict: $reason")

    class InvalidDirectoryIdentity(reason: String) :
        FileIndexException("Invalid directory identity: $reason")

    class NotFound(entity: String) : FileIndexException("Index $entity was not found")

    class InvalidState(reason: String) : FileIndexException("Invalid index state: $reason")

    class PersistenceFailure(cause: Throwable) :
        FileIndexException("File index persistence failed", cause)
}
