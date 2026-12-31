package com.nexus.data.repositories

import com.nexus.core.models.DirectoryIndexState
import com.nexus.core.models.IndexCoverage
import com.nexus.core.models.IndexedFile
import com.nexus.core.models.IndexIdentityConflict
import com.nexus.core.models.IndexSession
import com.nexus.core.storageapi.CancelIndexSessionRequest
import com.nexus.core.storageapi.CompleteIndexSessionRequest
import com.nexus.core.storageapi.DirectoryCompletion
import com.nexus.core.storageapi.FileIndexRepository
import com.nexus.core.storageapi.FailIndexSessionRequest
import com.nexus.core.storageapi.IndexPageCommit
import com.nexus.core.storageapi.IndexPageCommitResult
import com.nexus.core.storageapi.IndexSessionCompletionResult
import com.nexus.core.storageapi.RegisterDirectoryRequest
import com.nexus.core.storageapi.ResumeIndexSessionRequest
import com.nexus.core.storageapi.StartIndexSessionRequest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class DurableFileIndexRepository(
    private val store: FileIndexRepository,
) : FileIndexRepository {
    private val mutationMutex = Mutex()

    override suspend fun startSession(request: StartIndexSessionRequest): IndexSession =
        mutationMutex.withLock { store.startSession(request) }

    override suspend fun resumeSession(request: ResumeIndexSessionRequest): IndexSession =
        mutationMutex.withLock { store.resumeSession(request) }

    override suspend fun registerDirectory(request: RegisterDirectoryRequest): DirectoryIndexState =
        mutationMutex.withLock { store.registerDirectory(request) }

    override suspend fun commitPage(commit: IndexPageCommit): IndexPageCommitResult =
        mutationMutex.withLock { store.commitPage(commit) }

    override suspend fun completeDirectory(completion: DirectoryCompletion): DirectoryIndexState =
        mutationMutex.withLock { store.completeDirectory(completion) }

    override suspend fun completeSession(
        completion: CompleteIndexSessionRequest,
    ): IndexSessionCompletionResult = mutationMutex.withLock { store.completeSession(completion) }

    override suspend fun cancelSession(request: CancelIndexSessionRequest): IndexSession =
        mutationMutex.withLock { store.cancelSession(request) }

    override suspend fun failSession(request: FailIndexSessionRequest): IndexSession =
        mutationMutex.withLock { store.failSession(request) }

    override suspend fun findSession(sessionId: String): IndexSession? = store.findSession(sessionId)

    override suspend fun findDirectoryState(
        providerId: String,
        sourceId: String,
        directoryKey: String,
    ): DirectoryIndexState? = store.findDirectoryState(providerId, sourceId, directoryKey)

    override suspend fun findIndexedFile(recordId: String): IndexedFile? =
        store.findIndexedFile(recordId)

    override suspend fun identityConflicts(
        providerId: String,
        sourceId: String,
    ): List<IndexIdentityConflict> = store.identityConflicts(providerId, sourceId)

    override suspend fun coverage(providerId: String, sourceId: String): IndexCoverage =
        store.coverage(providerId, sourceId)
}
