package com.nexus.data.database

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import com.nexus.core.models.CoverageAccessScope
import com.nexus.core.models.DirectoryEnumerationQuality
import com.nexus.core.models.DirectoryIdentity
import com.nexus.core.models.DirectoryIdentityKind
import com.nexus.core.models.DirectoryIndexState
import com.nexus.core.models.DirectoryScanState
import com.nexus.core.models.FileIdentity
import com.nexus.core.models.IndexConflictReason
import com.nexus.core.models.IndexConflictState
import com.nexus.core.models.IndexCoverage
import com.nexus.core.models.IndexedFile
import com.nexus.core.models.IndexedFileLifecycleState
import com.nexus.core.models.IndexIdentityConflict
import com.nexus.core.models.IndexFailureReason
import com.nexus.core.models.IndexObservation
import com.nexus.core.models.IndexProgress
import com.nexus.core.models.IndexResumeState
import com.nexus.core.models.IndexSchemaVersions
import com.nexus.core.models.IndexSession
import com.nexus.core.models.IndexSessionOwnership
import com.nexus.core.models.IndexSessionState
import com.nexus.core.models.StorageSourceAccessState
import com.nexus.core.models.UnvisitedAreaState
import com.nexus.core.storageapi.AcknowledgeIndexConflictRequest
import com.nexus.core.storageapi.CANONICAL_METADATA_PAGE_SERIALIZATION_VERSION
import com.nexus.core.storageapi.LEGACY_CANONICAL_METADATA_PAGE_SERIALIZATION_VERSION
import com.nexus.core.storageapi.CancelIndexSessionRequest
import com.nexus.core.storageapi.ClaimDirectoryRequest
import com.nexus.core.storageapi.CompleteIndexSessionRequest
import com.nexus.core.storageapi.CreatePageAttemptRequest
import com.nexus.core.storageapi.DEFAULT_INDEX_LEASE_DURATION_MILLIS
import com.nexus.core.storageapi.DirectoryWorkClaim
import com.nexus.core.storageapi.DirectoryCompletion
import com.nexus.core.storageapi.FileIndexException
import com.nexus.core.storageapi.FileIndexRepository
import com.nexus.core.storageapi.FailIndexSessionRequest
import com.nexus.core.storageapi.IndexPageCommit
import com.nexus.core.storageapi.IndexPageCommitResult
import com.nexus.core.storageapi.IndexPageAttempt
import com.nexus.core.storageapi.IndexSessionCompletionResult
import com.nexus.core.storageapi.IndexWriteOwnership
import com.nexus.core.storageapi.ClassifyDiscoveryRequest
import com.nexus.core.storageapi.ReceivePageAttemptRequest
import com.nexus.core.storageapi.RefreshAccessSnapshotRequest
import com.nexus.core.storageapi.RegisterDirectoryRequest
import com.nexus.core.storageapi.ResumeIndexSessionRequest
import com.nexus.core.storageapi.Schema4FileIndexRepository
import com.nexus.core.storageapi.StartNewGenerationFallbackRequest
import com.nexus.core.storageapi.StartIndexSessionRequest
import kotlinx.coroutines.CancellationException
import java.security.MessageDigest
import java.util.UUID

class SqliteFileIndexStore(
    private val database: NexusDatabase,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
) : FileIndexRepository, Schema4FileIndexRepository {
    private val c = SqliteFileIndexMapper

    override suspend fun startSession(request: StartIndexSessionRequest): IndexSession = withErrors {
        requireSupported(request.schemaVersions)
        database.write { db -> startSession(db, request) }
    }

    override suspend fun resumeSession(request: ResumeIndexSessionRequest): IndexSession = withErrors {
        database.write { db -> resumeSession(db, request) }
    }

    override suspend fun registerDirectory(request: RegisterDirectoryRequest): DirectoryIndexState =
        withErrors {
            database.write { db -> registerDirectory(db, request) }
        }

    override suspend fun commitPage(commit: IndexPageCommit): IndexPageCommitResult = withErrors {
        requireSupported(commit.schemaVersions)
        database.write { db -> commitPage(db, commit) }
    }

    override suspend fun completeDirectory(completion: DirectoryCompletion): DirectoryIndexState =
        withErrors {
            database.write { db -> completeDirectory(db, completion) }
        }

    override suspend fun completeSession(
        completion: CompleteIndexSessionRequest,
    ): IndexSessionCompletionResult = withErrors {
        database.write { db -> completeSessionInternal(db, completion) }
    }

    override suspend fun cancelSession(request: CancelIndexSessionRequest): IndexSession = withErrors {
        database.write { db -> cancelSession(db, request) }
    }

    override suspend fun failSession(request: FailIndexSessionRequest): IndexSession = withErrors {
        database.write { db -> failSession(db, request) }
    }

    override suspend fun findSession(sessionId: String): IndexSession? = withErrors {
        database.read { db -> findSessionDb(db, sessionId) }
    }

    override suspend fun findDirectoryState(
        providerId: String,
        sourceId: String,
        directoryKey: String,
    ): DirectoryIndexState? = withErrors {
        database.read { db -> findDirectoryDb(db, providerId, sourceId, directoryKey) }
    }

    override suspend fun findIndexedFile(recordId: String): IndexedFile? = withErrors {
        database.read { db -> findFileDb(db, recordId) }
    }

    override suspend fun identityConflicts(
        providerId: String,
        sourceId: String,
    ): List<IndexIdentityConflict> = withErrors {
        database.read { db ->
            db.query(
                NexusDatabase.TABLE_INDEX_IDENTITY_CONFLICTS,
                null,
                "${c.PROVIDER_ID} = ? AND ${c.SOURCE_ID} = ?",
                arrayOf(providerId, sourceId),
                null,
                null,
                "${c.CREATED_AT} ASC",
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(c.conflictFromCursor(cursor))
                }
            }
        }
    }

    override suspend fun coverage(providerId: String, sourceId: String): IndexCoverage = withErrors {
        database.read { db -> coverageDb(db, providerId, sourceId) }
    }

    override suspend fun refreshAccessSnapshot(request: RefreshAccessSnapshotRequest): IndexSession =
        withErrors { database.writeImmediate { db -> refreshAccessSnapshotDb(db, request) } }

    internal suspend fun bootstrapAccessSnapshotForTest(request: RefreshAccessSnapshotRequest): IndexSession =
        withErrors { database.writeImmediate { db -> refreshAccessSnapshotDb(db, request, allowBootstrap = true) } }

    override suspend fun acknowledgeIdentityConflict(
        request: AcknowledgeIndexConflictRequest,
    ): IndexIdentityConflict = withErrors {
        database.writeImmediate { db -> acknowledgeIdentityConflictDb(db, request) }
    }

    override suspend fun claimDirectory(request: ClaimDirectoryRequest): DirectoryWorkClaim =
        withErrors { database.writeImmediate { db -> claimDirectoryDb(db, request) } }

    override suspend fun createPageAttempt(request: CreatePageAttemptRequest): IndexPageAttempt =
        withErrors { database.writeImmediate { db -> createPageAttemptDb(db, request) } }

    override suspend fun receivePageAttempt(request: ReceivePageAttemptRequest): IndexPageAttempt =
        withErrors { database.writeImmediate { db -> receivePageAttemptDb(db, request) } }

    override suspend fun classifyDiscovery(request: ClassifyDiscoveryRequest) = withErrors<Unit> {
        database.writeImmediate { db -> classifyDiscoveryDb(db, request) }
    }

    override suspend fun startNewGenerationFallback(
        request: StartNewGenerationFallbackRequest,
    ): IndexSession = withErrors {
        database.writeImmediate { db -> startSessionInternal(db, request.start, request.oldSessionId) }
    }

    override suspend fun reconcileSession(
        completion: CompleteIndexSessionRequest,
    ): IndexSessionCompletionResult = withErrors {
        database.writeImmediate { db -> completeSessionInternal(db, completion) }
    }

    private fun startSession(db: SQLiteDatabase, request: StartIndexSessionRequest): IndexSession =
        startSessionInternal(db, request, null)

    private fun startSessionInternal(
        db: SQLiteDatabase,
        request: StartIndexSessionRequest,
        oldSessionId: String?,
    ): IndexSession {
        requireSupported(request.schemaVersions)
        val runtime = findRuntimeDb(db, request.providerId, request.sourceId)
        val oldSession = oldSessionId?.let { findSessionDb(db, it) }
        if (oldSessionId != null) {
            require(oldSession != null) { "old session not found" }
            if (oldSession.state == IndexSessionState.RUNNING) {
                throw FileIndexException.ActiveSessionExists(oldSession.providerId, oldSession.sourceId)
            }
            if (oldSession.state == IndexSessionState.COMPLETED) {
                throw FileIndexException.InvalidState("completed sessions require a new session")
            }
            if (runtime?.activeSessionId != oldSession.sessionId ||
                runtime.generation != oldSession.generation ||
                runtime.fencingToken != oldSession.ownership?.fencingToken
            ) {
                throw FileIndexException.StaleSession(oldSession.sessionId)
            }
        }
        val active = findActiveSessionDb(db, request.providerId, request.sourceId)
        if (active != null && active.sessionId != oldSession?.sessionId) {
            throw FileIndexException.ActiveSessionExists(request.providerId, request.sourceId)
        }
        if (oldSessionId == null && runtime?.activeSessionId?.let { findSessionDb(db, it) }?.state ==
            IndexSessionState.RUNNING
        ) {
            throw FileIndexException.ActiveSessionExists(request.providerId, request.sourceId)
        }
        request.rootDirectory?.let { directory ->
            if (directory.schemaVersion != request.schemaVersions.directory) {
                throw FileIndexException.InvalidDirectoryIdentity("schema version mismatch")
            }
        }
        val generation = maxOf(
            runtime?.generation ?: 0L,
            maxGenerationDb(db, request.providerId, request.sourceId),
        ) + 1
        val now = clock()
        val databaseNow = databaseNowMs(db)
        val fence = nextFenceDb(db, request.providerId, request.sourceId)
        val owner = request.ownerId ?: idGenerator()
        val session = IndexSession(
            sessionId = idGenerator(),
            providerId = request.providerId,
            sourceId = request.sourceId,
            generation = generation,
            kind = request.kind,
            state = IndexSessionState.RUNNING,
            accessScope = request.accessScope,
            startedAtEpochMillis = now,
            completedAtEpochMillis = null,
            updatedAtEpochMillis = now,
            currentDirectoryKey = request.rootDirectory?.directoryKey,
            resumeState = null,
            progress = IndexProgress(
                directoriesDiscovered = if (request.rootDirectory == null) 0 else 1,
            ),
            schemaVersions = request.schemaVersions,
            ownership = IndexSessionOwnership(
                fencingToken = fence,
                ownerId = owner,
                leaseExpiresAtEpochMillis = databaseNow + request.leaseDurationMillis,
            ),
        )
        val values = c.sessionValues(session).apply { putAll(c.ownershipValues(session)) }.apply {
            put(
                "scope_initialization",
                if (request.rootDirectory == null) NexusDatabaseSchema6.SCOPE_UNSCOPED
                else NexusDatabaseSchema6.SCOPE_ROOT_COMMITTED,
            )
            if (request.rootDirectory == null) {
                putNull("legacy_requested_root_directory_key")
                putNull("legacy_requested_root_identity_kind")
                putNull("legacy_requested_provider_directory_id")
                putNull("legacy_requested_volume_id")
                putNull("legacy_requested_access_scope")
            } else {
                val directory = request.rootDirectory!!
                put("legacy_requested_root_directory_key", directory.directoryKey)
                put("legacy_requested_root_identity_kind", directory.kind.name)
                putNullableString("legacy_requested_provider_directory_id", directory.providerDirectoryId)
                putNullableString("legacy_requested_volume_id", directory.volumeId)
                put("legacy_requested_access_scope", session.accessScope.name)
            }
        }
        db.insertOrThrow(NexusDatabase.TABLE_INDEX_SESSIONS, null, values)
        insertRuntimeCasDb(db, request.providerId, request.sourceId, runtime, session, databaseNow)
        request.rootDirectory?.let { directory ->
            insertRequestedRootDb(db, session, directory)
            val state = DirectoryIndexState(
                directory = directory,
                sessionId = session.sessionId,
                generation = session.generation,
                state = DirectoryScanState.NOT_SCANNED,
                enumerationQuality = DirectoryEnumerationQuality.UNKNOWN,
                updatedAtEpochMillis = now,
                schemaVersions = session.schemaVersions,
            )
            upsertDirectoryDb(db, state)
            insertWorkDb(db, session, directory, databaseNow)
        }
        return requireSessionDb(db, session.sessionId)
    }

    private fun resumeSession(db: SQLiteDatabase, request: ResumeIndexSessionRequest): IndexSession {
        val session = findSessionDb(db, request.sessionId)
            ?: throw FileIndexException.NotFound("session")
        if (session.state == IndexSessionState.RUNNING) {
            throw FileIndexException.ActiveSessionExists(session.providerId, session.sourceId)
        }
        if (session.state == IndexSessionState.COMPLETED) {
            throw FileIndexException.InvalidState("completed sessions require a new session")
        }
        val expected = request.expectedOwnership
            ?: throw FileIndexException.InvalidState("schema-4 ownership required")
        requireResumeOwnershipDb(db, session, expected)
        val otherActive = findActiveSessionDb(db, session.providerId, session.sourceId)
        if (otherActive != null && otherActive.sessionId != session.sessionId) {
            throw FileIndexException.ActiveSessionExists(session.providerId, session.sourceId)
        }
        val requiresRevalidation = session.state == IndexSessionState.NEEDS_REVALIDATION ||
            session.failureReason == IndexFailureReason.PERMISSION_DENIED ||
            session.failureReason == IndexFailureReason.PERMISSION_REVOKED ||
            session.failureReason == IndexFailureReason.REVALIDATION_REQUIRED
        if (requiresRevalidation && !request.accessRevalidated) {
            throw FileIndexException.IncompatibleResume("revalidation required")
        }
        val resume = session.resumeState
            ?: throw FileIndexException.IncompatibleResume("no persisted resume state")
        if (request.resumeState != null && request.resumeState != resume) {
            throw FileIndexException.IncompatibleResume("resume state mismatch")
        }
        validateResumeStateDb(db, session, resume)
        val access = requireCurrentAccessDb(db, session)
        requireCompatibleWorkDb(db, session)
        val databaseNow = databaseNowMs(db)
        val newFence = nextFenceDb(db, session.providerId, session.sourceId)
        val updated = session.copy(
            state = IndexSessionState.RUNNING,
            completedAtEpochMillis = null,
            updatedAtEpochMillis = clock(),
            cancelRequested = false,
            failureReason = null,
            ownership = IndexSessionOwnership(
                fencingToken = newFence,
                ownerId = idGenerator(),
                leaseExpiresAtEpochMillis = databaseNow + DEFAULT_INDEX_LEASE_DURATION_MILLIS,
            ),
        )
        val values = c.sessionValues(updated).apply { putAll(c.ownershipValues(updated)) }
        val sessionUpdated = db.update(
            NexusDatabase.TABLE_INDEX_SESSIONS,
            values,
            "session_id = ? AND generation = ? AND state = ? AND fencing_token = ?",
            arrayOf(
                session.sessionId,
                session.generation.toString(),
                session.state.name,
                session.ownership?.fencingToken.toString(),
            ),
        )
        if (sessionUpdated != 1) throw FileIndexException.StaleSession(session.sessionId)
        updateRuntimeFenceDb(
            db,
            session.providerId,
            session.sourceId,
            session.generation,
            session.sessionId,
            session.ownership?.fencingToken,
            newFence,
            databaseNow,
        )
        rebindWorkDb(db, session, access.revision, databaseNow)
        return requireSessionDb(db, session.sessionId)
    }

    private fun registerDirectory(
        db: SQLiteDatabase,
        request: RegisterDirectoryRequest,
    ): DirectoryIndexState {
        val session = activeSessionForWriteDb(db, request.sessionId, request.generation, request.ownership)
        requireDirectoryScope(request.directory, session)
        if (request.directory.schemaVersion != session.schemaVersions.directory) {
            throw FileIndexException.InvalidDirectoryIdentity("schema version mismatch")
        }
        val key = request.directory.directoryKey
            ?: throw FileIndexException.InvalidDirectoryIdentity("directory is not resumable")
        val root = findRootDb(db, session)
            ?: throw FileIndexException.IncompatibleResume("requested root is missing")
        if (request.directory != root.directory) {
            throw FileIndexException.InvalidDirectoryIdentity("directory scope proof is required")
        }
        val existing = findDirectoryDb(db, session.providerId, session.sourceId, key)
        if (existing?.sessionId == session.sessionId && existing.generation == session.generation) {
            return existing
        }
        val now = clock()
        val state = DirectoryIndexState(
            directory = request.directory,
            sessionId = session.sessionId,
            generation = session.generation,
            state = DirectoryScanState.NOT_SCANNED,
            enumerationQuality = DirectoryEnumerationQuality.UNKNOWN,
            updatedAtEpochMillis = now,
            schemaVersions = session.schemaVersions,
        )
        upsertDirectoryDb(db, state)
        if (existing == null) {
            insertWorkDb(db, session, root.directory, databaseNowMs(db))
            upsertSessionDb(
                db,
                session.copy(
                    progress = session.progress.copy(
                        directoriesDiscovered = session.progress.directoriesDiscovered + 1,
                    ),
                    updatedAtEpochMillis = now,
                ),
            )
        }
        return state
    }

    private fun commitPage(db: SQLiteDatabase, commit: IndexPageCommit): IndexPageCommitResult {
        val session = activeSessionForWriteDb(db, commit.sessionId, commit.generation, commit.ownership)
        if (commit.schemaVersions != session.schemaVersions) {
            throw FileIndexException.IncompatibleResume("schema version mismatch")
        }
        validateCommitIdentity(commit, session)
        requireDirectoryScope(commit.directory, session)
        val directoryKey = commit.directory.directoryKey
            ?: throw FileIndexException.InvalidDirectoryIdentity("directory is not resumable")
        val existingCommit = findPageCommitDb(db, commit.commitId)
        if (existingCommit != null) {
            validateReplayOwnershipDb(db, commit, session, existingCommit)
            if (!pageCommitMatchesDb(db, commit, existingCommit)) {
                throw FileIndexException.IdentityConflict("page commit reuse")
            }
            return pageCommitResultDb(db, commit)
        }
        val access = requireCurrentAccessDb(db, session)
        val existingDirectory = findDirectoryDb(db, session.providerId, session.sourceId, directoryKey)
        validatePagePosition(commit, session, existingDirectory)
        val prepared = preparePageAttemptDb(db, commit, session, access)
        validatePageChainDb(db, commit, session, prepared)
        val now = clock()
        val outcome = applyObservationsDb(db, commit, session, prepared)
        db.insertOrThrow(
            NexusDatabase.TABLE_INDEX_PAGE_COMMITS,
            null,
            schema4PageCommitValues(commit, prepared, now),
        )
        markAttemptCommittedDb(db, session, commit, prepared)
        val directoryState = if (existingDirectory == null ||
            existingDirectory.sessionId != session.sessionId ||
            existingDirectory.generation != session.generation
        ) {
            DirectoryIndexState(
                directory = commit.directory,
                sessionId = session.sessionId,
                generation = session.generation,
                state = DirectoryScanState.SCANNING,
                lastPageIndex = commit.pageIndex,
                nextPageToken = commit.nextPageToken,
                tokenVersion = commit.tokenVersion,
                enumerationQuality = DirectoryEnumerationQuality.IN_PROGRESS,
                updatedAtEpochMillis = now,
                schemaVersions = commit.schemaVersions,
            )
        } else {
            existingDirectory.copy(
                state = DirectoryScanState.SCANNING,
                lastPageIndex = commit.pageIndex,
                nextPageToken = commit.nextPageToken,
                tokenVersion = commit.tokenVersion,
                enumerationQuality = DirectoryEnumerationQuality.IN_PROGRESS,
                failureReason = null,
                updatedAtEpochMillis = now,
                completedAtEpochMillis = null,
                reconciledAtEpochMillis = null,
                schemaVersions = commit.schemaVersions,
            )
        }
        upsertDirectoryDb(db, directoryState)
        updateWorkAfterPageDb(db, session, commit, prepared, now)
        val resume = if (commit.nextPageToken == null) {
            null
        } else {
            IndexResumeState(
                providerId = session.providerId,
                sourceId = session.sourceId,
                sessionId = session.sessionId,
                generation = session.generation,
                directory = commit.directory,
                pageIndex = commit.pageIndex + 1,
                pageToken = commit.nextPageToken,
                tokenVersion = commit.tokenVersion,
                schemaVersions = commit.schemaVersions,
            )
        }
        val updatedSession = session.copy(
            currentDirectoryKey = directoryKey,
            resumeState = resume,
            progress = session.progress.copy(
                itemsObserved = session.progress.itemsObserved + commit.observations.size,
                itemsNew = session.progress.itemsNew + outcome.inserted,
                itemsUpdated = session.progress.itemsUpdated + outcome.updated,
                itemsWithIncompleteMetadata = session.progress.itemsWithIncompleteMetadata +
                    commit.observations.count { it.metadata.unknownMetadataFields.isNotEmpty() },
                identityConflicts = session.progress.identityConflicts + outcome.conflicts,
            ),
            updatedAtEpochMillis = now,
        )
        upsertSessionDb(db, updatedSession)
        return IndexPageCommitResult(
            session = updatedSession,
            directoryState = directoryState,
            inserted = outcome.inserted,
            updated = outcome.updated,
            conflicts = outcome.conflicts,
            ownership = commit.ownership!!.copy(
                claimFencingToken = prepared.claimFencingToken,
                attemptId = prepared.attemptId,
                accessRevision = prepared.accessRevision,
            ),
        )
    }

    private fun validateCommitIdentity(commit: IndexPageCommit, session: IndexSession) {
        if (commit.directory.schemaVersion != session.schemaVersions.directory) {
            throw FileIndexException.InvalidDirectoryIdentity("directory schema version mismatch")
        }
        if (commit.observations.map { it.rowIndex }.toSet().size != commit.observations.size ||
            commit.observations.map { it.observationId }.toSet().size != commit.observations.size
        ) {
            throw FileIndexException.IdentityConflict("duplicate observation coordinates")
        }
        commit.observations.forEach { observation ->
            if (observation.identity.schemaVersion != session.schemaVersions.identity ||
                observation.parentDirectory.schemaVersion != session.schemaVersions.directory ||
                observation.identity.providerId != session.providerId ||
                observation.identity.sourceId != session.sourceId ||
                observation.parentDirectory.providerId != session.providerId ||
                observation.parentDirectory.sourceId != session.sourceId
            ) {
                throw FileIndexException.InvalidDirectoryIdentity("observation identity schema mismatch")
            }
        }
    }

    private fun validateReplayOwnershipDb(
        db: SQLiteDatabase,
        commit: IndexPageCommit,
        session: IndexSession,
        row: PageCommitRow,
    ) {
        val attemptId = row.attemptId
            ?: throw FileIndexException.IdentityConflict("legacy page replay is not acknowledgeable")
        val ownership = commit.ownership
            ?: throw FileIndexException.InvalidState("schema-4 ownership required")
        val access = requireCurrentAccessDb(db, session)
        val work = findWorkDb(db, session.sessionId, session.generation, row.directoryKey)
            ?: throw FileIndexException.StaleSession(session.sessionId)
        val attempt = requirePageAttemptDb(db, attemptId)
        val databaseNow = databaseNowMs(db)
        if (row.canonicalSerializationVersion == LEGACY_CANONICAL_METADATA_PAGE_SERIALIZATION_VERSION ||
            row.canonicalSerializationVersion != CANONICAL_METADATA_PAGE_SERIALIZATION_VERSION ||
            attempt.state != "COMMITTED" || attempt.sessionId != row.sessionId ||
            attempt.generation != row.generation || attempt.workId != row.workId ||
            attempt.directoryKey != row.directoryKey || attempt.enumerationId != row.enumerationId ||
            attempt.pageIndex != row.pageIndex ||
            attempt.sessionFencingToken != row.sessionFencingToken ||
            attempt.claimFencingToken != row.claimFencingToken || attempt.accessRevision != row.accessRevision ||
            row.workId != work.workId || row.enumerationId != work.enumerationId ||
            row.directoryIdentityKind != work.directoryIdentityKind ||
            row.providerDirectoryId != work.providerDirectoryId || row.volumeId != work.volumeId ||
            row.directorySchemaVersion != work.directorySchemaVersion ||
            attempt.directoryIdentityKind != work.directoryIdentityKind ||
            attempt.providerDirectoryId != work.providerDirectoryId ||
            attempt.volumeId != work.volumeId || attempt.directorySchemaVersion != work.directorySchemaVersion ||
            ownership.sessionFencingToken != row.sessionFencingToken ||
            ownership.claimFencingToken != row.claimFencingToken ||
            ownership.attemptId != attemptId || ownership.accessRevision != row.accessRevision ||
            row.accessRevision != access.revision || work.claimFence != row.claimFencingToken ||
            work.claimOwnerId != ownership.ownerId || work.claimLease == null ||
            databaseNow >= work.claimLease || work.accessRevision != access.revision ||
            (work.activeAttemptId != null && work.activeAttemptId != attemptId) ||
            !work.scopeProven || work.directoryKey != access.rootDirectoryKey ||
            work.rootDirectoryKey != access.rootDirectoryKey
        ) {
            throw FileIndexException.StaleSession(session.sessionId)
        }
    }

    private fun completeDirectory(
        db: SQLiteDatabase,
        completion: DirectoryCompletion,
    ): DirectoryIndexState {
        val session = activeSessionForWriteDb(db, completion.sessionId, completion.generation, completion.ownership)
        requireDirectoryScope(completion.directory, session)
        val key = completion.directory.directoryKey
            ?: throw FileIndexException.InvalidDirectoryIdentity("directory is not resumable")
        val state = findDirectoryDb(db, session.providerId, session.sourceId, key)
            ?: throw FileIndexException.NotFound("directory state")
        if (state.sessionId != session.sessionId || state.generation != session.generation) {
            throw FileIndexException.StaleSession(session.sessionId)
        }
        if (state.lastPageIndex != completion.pageIndex) {
            throw FileIndexException.InvalidState("directory page mismatch")
        }
        val work = findWorkDb(db, session.sessionId, session.generation, key)
            ?: throw FileIndexException.NotFound("directory work")
        val now = clock()
        val complete = completion.enumerationQuality == DirectoryEnumerationQuality.COMPLETE_FLOW &&
            !completion.mutationObserved && state.nextPageToken == null &&
            validateTerminalChainDb(
                db,
                session,
                work,
                state.lastPageIndex,
                session.ownership?.fencingToken ?: throw FileIndexException.StaleSession(session.sessionId),
            )
        val updatedState = if (complete) {
            state.copy(
                state = DirectoryScanState.FULLY_SCANNED,
                enumerationQuality = DirectoryEnumerationQuality.COMPLETE_FLOW,
                failureReason = null,
                updatedAtEpochMillis = now,
                completedAtEpochMillis = now,
                reconciledAtEpochMillis = null,
            )
        } else {
            val mutation = completion.mutationObserved ||
                completion.enumerationQuality == DirectoryEnumerationQuality.MUTATION_RISK
            val failure = completion.failureReason
            val scanState = when {
                mutation -> DirectoryScanState.NEEDS_REVALIDATION
                failure == IndexFailureReason.PERMISSION_REVOKED ->
                    DirectoryScanState.PERMISSION_REVOKED
                failure == IndexFailureReason.TEMPORARILY_UNAVAILABLE ->
                    DirectoryScanState.TEMPORARILY_INACCESSIBLE
                failure == IndexFailureReason.REVALIDATION_REQUIRED ->
                    DirectoryScanState.NEEDS_REVALIDATION
                failure != null -> DirectoryScanState.FAILED
                completion.enumerationQuality == DirectoryEnumerationQuality.FAILED ->
                    DirectoryScanState.FAILED
                else -> DirectoryScanState.PARTIALLY_SCANNED
            }
            state.copy(
                state = scanState,
                enumerationQuality = if (mutation) {
                    DirectoryEnumerationQuality.MUTATION_RISK
                } else {
                    completion.enumerationQuality
                },
                failureReason = if (mutation) IndexFailureReason.REVALIDATION_REQUIRED else failure,
                updatedAtEpochMillis = now,
                completedAtEpochMillis = null,
                reconciledAtEpochMillis = null,
            )
        }
        upsertDirectoryDb(db, updatedState)
        updateWorkAfterCompletionDb(db, session, completion, work, complete, now)
        val updatedSession = session.copy(
            currentDirectoryKey = key,
            progress = session.progress.copy(
                directoriesCompleted = session.progress.directoriesCompleted + if (complete) 1 else 0,
                directoriesFailed = session.progress.directoriesFailed + if (complete) 0 else 1,
            ),
            resumeState = if (complete) null else session.resumeState,
            updatedAtEpochMillis = now,
        )
        upsertSessionDb(db, updatedSession)
        return updatedState
    }

    private fun updateWorkAfterCompletionDb(
        db: SQLiteDatabase,
        session: IndexSession,
        completion: DirectoryCompletion,
        work: WorkRow,
        complete: Boolean,
        now: Long,
    ) {
        val ownership = completion.ownership
            ?: throw FileIndexException.InvalidState("schema-4 ownership required")
        val claimFence = ownership.claimFencingToken
            ?: throw FileIndexException.InvalidState("schema-4 claim fencing is required")
        val databaseNow = databaseNowMs(db)
        val access = requireCurrentAccessDb(db, session)
        if (!work.requiredTraversal || !work.scopeProven ||
            work.directoryKey != access.rootDirectoryKey || work.rootDirectoryKey != access.rootDirectoryKey ||
            work.accessRevision != access.revision || work.claimOwnerId != ownership.ownerId ||
            work.claimLease == null || databaseNow >= work.claimLease || claimFence != work.claimFence
        ) {
            throw FileIndexException.StaleSession(session.sessionId)
        }
        work.activeAttemptId?.let { attemptId ->
            val attempt = requirePageAttemptDb(db, attemptId)
            if (attempt.state != "COMMITTED") {
                throw FileIndexException.InvalidState("directory has an uncommitted attempt")
            }
        }
        val mutation = completion.mutationObserved ||
            completion.enumerationQuality == DirectoryEnumerationQuality.MUTATION_RISK
        val failed = completion.failureReason != null ||
            completion.enumerationQuality == DirectoryEnumerationQuality.FAILED
        val executionState = when {
            complete -> "COMPLETED"
            mutation -> "DEFERRED"
            failed -> "FAILED"
            else -> "PARTIALLY_COMPLETED"
        }
        val terminalOutcome = when {
            complete -> "COMPLETED"
            mutation -> "DEFERRED"
            failed -> "FAILED"
            else -> null
        }
        val values = ContentValues().apply {
            put("execution_state", executionState)
            if (terminalOutcome == null) putNull("terminal_outcome") else put("terminal_outcome", terminalOutcome)
            if (terminalOutcome == null) {
                putNull("terminal_enumeration_id")
                putNull("terminal_page_index")
            } else {
                put("terminal_enumeration_id", work.enumerationId)
                put("terminal_page_index", work.lastCommittedPageIndex)
            }
            put(
                "consistency_class",
                when {
                    mutation -> "MUTATION_DETECTED"
                    failed -> "UNKNOWN"
                    else -> completion.consistencyClass
                },
            )
            put("reconciliation_eligible", if (complete && completion.reconciliationEligible) 1 else 0)
            put("access_block_reason", "NONE")
            put("claim_fencing_token", work.claimFence + 1)
            putNull("claim_owner_id")
            putNull("claim_lease_expires_at_epoch_millis")
            putNull("active_attempt_id")
            put("updated_at_epoch_millis", now)
        }
        val updated = db.update(
            NexusDatabase.TABLE_INDEX_DIRECTORY_WORK,
            values,
            "work_id = ? AND claim_fencing_token = ? AND claim_owner_id = ? " +
                "AND claim_lease_expires_at_epoch_millis > ?",
            arrayOf(
                work.workId,
                claimFence.toString(),
                ownership.ownerId,
                databaseNow.toString(),
            ),
        )
        if (updated != 1) throw FileIndexException.StaleSession(session.sessionId)
    }

    private fun completeSessionInternal(
        db: SQLiteDatabase,
        completion: CompleteIndexSessionRequest,
    ): IndexSessionCompletionResult {
        val existing = findSessionDb(db, completion.sessionId)
        if (existing?.state == IndexSessionState.COMPLETED && existing.generation == completion.generation) {
            val stored = db.rawQuery(
                "SELECT reconciliation_result, reconciliation_proof_id FROM index_sessions " +
                    "WHERE session_id = ? AND generation = ?",
                arrayOf(existing.sessionId, existing.generation.toString()),
            ).use { cursor ->
                if (!cursor.moveToFirst()) null else {
                    val result = if (cursor.isNull(0)) null else cursor.getString(0)
                    val proofId = if (cursor.isNull(1)) null else cursor.getString(1)
                    result to proofId
                }
            }
            val storedResult = stored?.first
            val storedProofId = stored?.second
            if (storedResult != "COMPLETED" || storedProofId == null) {
                return IndexSessionCompletionResult(existing, false, existing.progress.itemsStale)
            }
            val proof = findReconciliationProofDb(db, existing.sessionId, existing.generation)
            if (proof == null || proof.evidenceState != NexusDatabaseSchema6.EVIDENCE_VERIFIED ||
                proof.proofId != storedProofId ||
                (completion.reconciliationProofId != null &&
                    completion.reconciliationProofId != storedProofId)
            ) {
                return IndexSessionCompletionResult(existing, false, existing.progress.itemsStale)
            }
            validateReconciliationReplayOwnershipDb(db, existing, proof, completion.ownership)
            val reconciled = try {
                val access = requireCurrentAccessDb(db, existing)
                proof.result == "COMPLETED" && proof.accessRevision == access.revision &&
                    proof.rootDirectoryKey == access.rootDirectoryKey &&
                    proof.requestedScope == access.requestedScope &&
                    strictReconciliationEligibleDb(
                        db,
                        existing,
                        access,
                        proof.originalSessionFencingToken,
                    )
            } catch (_: FileIndexException.IncompatibleResume) {
                false
            } catch (_: IllegalArgumentException) {
                false
            }
            return IndexSessionCompletionResult(
                existing,
                reconciled,
                existing.progress.itemsStale,
                if (reconciled) storedProofId else null,
            )
        }
        val session = activeSessionForWriteDb(db, completion.sessionId, completion.generation, completion.ownership)
        val states = directoryStatesForSessionDb(db, session)
        val allComplete = states.all {
            it.state == DirectoryScanState.FULLY_SCANNED &&
                it.enumerationQuality == DirectoryEnumerationQuality.COMPLETE_FLOW
        }
        val now = clock()
        val eligible = try {
            allComplete && strictReconciliationEligibleDb(
                db,
                session,
                requireCurrentAccessDb(db, session),
                session.ownership?.fencingToken ?: throw FileIndexException.StaleSession(session.sessionId),
            )
        } catch (_: FileIndexException.IncompatibleResume) {
            false
        }
        if (!eligible) {
            val needsRevalidation = states.any { it.state == DirectoryScanState.NEEDS_REVALIDATION }
            val updated = session.copy(
                state = if (needsRevalidation) {
                    IndexSessionState.NEEDS_REVALIDATION
                } else {
                    IndexSessionState.PARTIALLY_COMPLETED
                },
                completedAtEpochMillis = now,
                updatedAtEpochMillis = now,
                failureReason = if (needsRevalidation) {
                    IndexFailureReason.REVALIDATION_REQUIRED
                } else {
                    null
                },
            )
            val transitioned = transitionSessionOwnershipDb(
                db,
                session,
                updated,
                reconciliationResult = "NOT_ELIGIBLE",
            )
            return IndexSessionCompletionResult(transitioned, false, 0)
        }
        val access = requireCurrentAccessDb(db, session)
        val newFence = nextFenceDb(db, session.providerId, session.sourceId)
        val proofId = idGenerator()
        insertReconciliationProofDb(db, session, access, newFence, proofId)
        val staleCandidates = reconcileCompletedDirectoriesDb(
            db,
            session,
            states,
            now,
            proofId,
            applyChanges = false,
        )
        val updated = session.copy(
            state = IndexSessionState.COMPLETED,
            completedAtEpochMillis = now,
            updatedAtEpochMillis = now,
            currentDirectoryKey = null,
            resumeState = null,
            progress = session.progress.copy(itemsStale = session.progress.itemsStale + staleCandidates),
            failureReason = null,
        )
        val transitioned = transitionSessionOwnershipDb(
            db,
            session,
            updated,
            reconciliationResult = "COMPLETED",
            reconciliationProofId = proofId,
            newFenceOverride = newFence,
        )
        reconcileCompletedDirectoriesDb(db, session, states, now, proofId, applyChanges = true)
        return IndexSessionCompletionResult(transitioned, true, staleCandidates, proofId)
    }

    private fun cancelSession(
        db: SQLiteDatabase,
        request: CancelIndexSessionRequest,
    ): IndexSession {
        val session = activeSessionForWriteDb(db, request.sessionId, request.generation, request.ownership)
        val now = clock()
        val updated = session.copy(
            state = IndexSessionState.CANCELLED,
            completedAtEpochMillis = now,
            updatedAtEpochMillis = now,
            cancelRequested = true,
            failureReason = IndexFailureReason.CANCELLED,
        )
        markCurrentDirectoryInterruptedDb(db, session, IndexFailureReason.CANCELLED, now)
        return transitionSessionOwnershipDb(db, session, updated)
    }

    private fun failSession(db: SQLiteDatabase, request: FailIndexSessionRequest): IndexSession {
        val session = activeSessionForWriteDb(db, request.sessionId, request.generation, request.ownership)
        val now = clock()
        val updated = session.copy(
            state = if (request.reason == IndexFailureReason.REVALIDATION_REQUIRED) {
                IndexSessionState.NEEDS_REVALIDATION
            } else {
                IndexSessionState.FAILED
            },
            completedAtEpochMillis = now,
            updatedAtEpochMillis = now,
            failureReason = request.reason,
        )
        markCurrentDirectoryInterruptedDb(db, session, request.reason, now)
        return transitionSessionOwnershipDb(db, session, updated)
    }

    private fun applyObservationsDb(
        db: SQLiteDatabase,
        commit: IndexPageCommit,
        session: IndexSession,
        prepared: PreparedAttempt? = null,
    ): ObservationOutcome {
        var inserted = 0
        var updated = 0
        var conflicts = 0
        commit.observations.forEach { observation ->
            recordDirectoryDiscoveryDb(db, commit, session, observation, prepared)
            val existingObservation = findObservationDb(db, observation.observationId)
            if (existingObservation != null) {
                val existingObservationFile = existingObservation.recordId?.let { findFileDb(db, it) }
                if (!existingObservation.matches(
                        commit,
                        observation,
                        existingObservationFile,
                        checkFile = true,
                    )
                ) {
                    recordConflictDb(
                        db,
                        commit,
                        observation,
                        existingObservation.recordId,
                        IndexConflictReason.DUPLICATE_OBSERVATION,
                    )
                    conflicts++
                }
                return@forEach
            }
            val identityKey = observation.identity.providerIdentityKey
            val existingFile = identityKey?.let { findFileByIdentityDb(db, session, it) }
            if (existingFile != null) {
                if (existingFile.lastSessionGeneration > commit.generation ||
                    existingFile.lifecycleState == IndexedFileLifecycleState.CONFLICT
                ) {
                    recordConflictDb(
                        db,
                        commit,
                        observation,
                        existingFile.recordId,
                        IndexConflictReason.STALE_WRITE,
                    )
                    insertObservationDb(db, commit, observation, existingFile.recordId, "CONFLICT", prepared)
                    conflicts++
                    return@forEach
                }
                val sameParent = existingFile.parentDirectory?.directoryKey ==
                    observation.parentDirectory.directoryKey
                val sameLocation = existingFile.currentLocation?.locationKey ==
                    observation.location.locationKey
                val updatedFile = existingFile.copy(
                    currentLocation = observation.location,
                    parentDirectory = observation.parentDirectory,
                    parentRecordId = if (sameParent) existingFile.parentRecordId else null,
                    metadata = observation.metadata,
                    lifecycleState = IndexedFileLifecycleState.CURRENT,
                    lastObservedAtEpochMillis = observation.observedAtEpochMillis,
                    lastSessionId = session.sessionId,
                    lastSessionGeneration = session.generation,
                    reconciliationSessionId = null,
                    reconciliationGeneration = 0,
                    reconciliationProofId = null,
                )
                upsertFileDb(db, updatedFile)
                insertObservationDb(
                    db,
                    commit,
                    observation,
                    existingFile.recordId,
                    if (sameParent && sameLocation) "MATCHED" else "MOVED",
                    prepared,
                )
                updated++
                return@forEach
            }
            val locationKey = observation.location.locationKey
            val locationConflict = locationKey?.let {
                findFileByLocationDb(db, session.providerId, session.sourceId, it)
            }
            if (locationConflict != null) {
                recordConflictDb(
                    db,
                    commit,
                    observation,
                    locationConflict.recordId,
                    IndexConflictReason.LOCATION_COLLISION,
                )
                insertObservationDb(
                    db,
                    commit,
                    observation,
                    locationConflict.recordId,
                    "CONFLICT",
                    prepared,
                )
                conflicts++
                return@forEach
            }
            val file = IndexedFile(
                recordId = idGenerator(),
                identity = observation.identity,
                currentLocation = observation.location,
                parentDirectory = observation.parentDirectory,
                metadata = observation.metadata,
                lifecycleState = IndexedFileLifecycleState.CURRENT,
                firstObservedAtEpochMillis = observation.observedAtEpochMillis,
                lastObservedAtEpochMillis = observation.observedAtEpochMillis,
                lastSessionId = session.sessionId,
                lastSessionGeneration = session.generation,
            )
            upsertFileDb(db, file)
            insertObservationDb(db, commit, observation, file.recordId, "NEW", prepared)
            inserted++
        }
        return ObservationOutcome(inserted, updated, conflicts)
    }

    private fun validatePagePosition(
        commit: IndexPageCommit,
        session: IndexSession,
        existing: DirectoryIndexState?,
    ) {
        if (commit.pageIndex == 0) {
            if (commit.pageToken != null) {
                throw FileIndexException.IncompatibleResume("initial page has a token")
            }
            return
        }
        if (existing == null || existing.sessionId != session.sessionId ||
            existing.generation != session.generation
        ) {
            throw FileIndexException.IncompatibleResume("directory session mismatch")
        }
        if (commit.pageIndex != existing.lastPageIndex + 1) {
            throw FileIndexException.InvalidState("page index is not sequential")
        }
        if (existing.nextPageToken != commit.pageToken || existing.tokenVersion != commit.tokenVersion) {
            throw FileIndexException.IncompatibleResume("page token mismatch")
        }
    }

    private fun reconcileCompletedDirectoriesDb(
        db: SQLiteDatabase,
        session: IndexSession,
        states: List<DirectoryIndexState>,
        now: Long,
        reconciliationProofId: String,
        applyChanges: Boolean = true,
    ): Int {
        if (states.isEmpty()) return 0
        val keys = states.map { it.directory.directoryKey!! }
        val placeholders = keys.joinToString(",") { "?" }
        val selection = buildString {
            append("provider_id = ? AND source_id = ? AND parent_directory_key IN (")
            append(placeholders)
            append(") AND (last_session_id IS NULL OR last_session_id != ?) ")
            append("AND last_session_generation <= ? ")
            append("AND (reconciliation_session_id IS NULL OR ")
            append("(reconciliation_session_id = ? AND reconciliation_generation < ?)) ")
            append("AND NOT EXISTS (SELECT 1 FROM index_observations o ")
            append("WHERE o.record_id = indexed_files.record_id AND o.session_id = ? AND o.generation = ?) ")
            append("AND lifecycle_state NOT IN ('STALE_CANDIDATE', 'CONFLICT', 'SOURCE_REMOVED', 'DELETED_CONFIRMED')")
        }
        val args = mutableListOf<String?>()
        args += session.providerId
        args += session.sourceId
        args += keys
        args += session.sessionId
        args += session.generation.toString()
        args += session.sessionId
        args += session.generation.toString()
        args += session.sessionId
        args += session.generation.toString()
        val count = countRawDb(db, "SELECT COUNT(*) FROM indexed_files WHERE $selection", args.toTypedArray())
        if (!applyChanges) return count
        if (count > 0) {
            val updateArgs = mutableListOf<String?>()
            updateArgs += session.sessionId
            updateArgs += session.generation.toString()
            updateArgs += reconciliationProofId
            updateArgs += args
            db.execSQL(
                "UPDATE indexed_files SET lifecycle_state = 'STALE_CANDIDATE', " +
                    "reconciliation_session_id = ?, reconciliation_generation = ?, " +
                    "reconciliation_proof_id = ? WHERE $selection",
                updateArgs.toTypedArray(),
            )
        }
        val updateValues = ContentValues().apply {
            put(c.RECONCILED_AT, now)
        }
        db.update(
            NexusDatabase.TABLE_DIRECTORY_INDEX_STATES,
            updateValues,
            "session_id = ? AND generation = ? AND state = 'FULLY_SCANNED'",
            arrayOf(session.sessionId, session.generation.toString()),
        )
        return count
    }

    private fun markCurrentDirectoryInterruptedDb(
        db: SQLiteDatabase,
        session: IndexSession,
        reason: IndexFailureReason,
        now: Long,
    ) {
        val key = session.currentDirectoryKey ?: return
        val state = findDirectoryDb(db, session.providerId, session.sourceId, key) ?: return
        if (state.sessionId != session.sessionId || state.generation != session.generation) return
        val scanState = when (reason) {
            IndexFailureReason.PERMISSION_REVOKED -> DirectoryScanState.PERMISSION_REVOKED
            IndexFailureReason.TEMPORARILY_UNAVAILABLE -> DirectoryScanState.TEMPORARILY_INACCESSIBLE
            IndexFailureReason.REVALIDATION_REQUIRED -> DirectoryScanState.NEEDS_REVALIDATION
            else -> DirectoryScanState.PARTIALLY_SCANNED
        }
        upsertDirectoryDb(
            db,
            state.copy(
                state = scanState,
                enumerationQuality = when (reason) {
                    IndexFailureReason.PERMISSION_DENIED,
                    IndexFailureReason.PERMISSION_REVOKED,
                    -> DirectoryEnumerationQuality.PERMISSION_LIMITED
                    IndexFailureReason.TEMPORARILY_UNAVAILABLE ->
                        DirectoryEnumerationQuality.INTERRUPTED
                    else -> DirectoryEnumerationQuality.FAILED
                },
                failureReason = reason,
                updatedAtEpochMillis = now,
                completedAtEpochMillis = null,
                reconciledAtEpochMillis = null,
            ),
        )
    }

    private fun coverageDb(db: SQLiteDatabase, providerId: String, sourceId: String): IndexCoverage {
        val descriptorState = sourceAccessStateDb(db, providerId, sourceId)
        val descriptorLastCheck = sourceDescriptorLastCheckDb(db, providerId, sourceId)
        val latestSession = latestSessionDb(db, providerId, sourceId)
        val scope = latestSession?.accessScope ?: CoverageAccessScope.UNKNOWN
        val scopeInitialization = latestSession?.let { session ->
            db.rawQuery(
                "SELECT scope_initialization FROM index_sessions WHERE session_id = ? AND generation = ?",
                arrayOf(session.sessionId, session.generation.toString()),
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        } ?: NexusDatabaseSchema6.SCOPE_UNSCOPED
        val scopeValid = latestSession != null &&
            scopeInitialization == NexusDatabaseSchema6.SCOPE_ROOT_COMMITTED
        val root = if (scopeValid) latestSession?.let { findRootDb(db, it) } else null
        val currentAccess = latestSession?.let { session ->
            db.rawQuery(
                "SELECT s.access_state, s.coverage_granted, s.coverage_root_directory_key, " +
                    "s.coverage_requested_scope, s.created_at_epoch_millis FROM index_session_access p " +
                    "LEFT JOIN index_session_access_snapshots s ON s.session_id = p.session_id " +
                    "AND s.generation = p.generation AND s.access_revision = p.access_revision " +
                    "WHERE p.session_id = ? AND p.generation = ? " +
                    "AND p.access_revision = (SELECT MAX(latest.access_revision) " +
                    "FROM index_session_access_snapshots latest " +
                    "WHERE latest.session_id = p.session_id AND latest.generation = p.generation)",
                arrayOf(session.sessionId, session.generation.toString()),
            ).use { cursor ->
                if (!cursor.moveToFirst()) {
                    null
                } else {
                    AccessSnapshotRow(
                        accessState = if (cursor.isNull(0)) "" else cursor.getString(0),
                        coverageGranted = !cursor.isNull(1) && cursor.getInt(1) == 1,
                        coverageRootDirectoryKey = if (cursor.isNull(2)) null else cursor.getString(2),
                        coverageRequestedScope = if (cursor.isNull(3)) "" else cursor.getString(3),
                        createdAtEpochMillis = if (cursor.isNull(4)) null else cursor.getLong(4),
                    )
                }
            }
        }
        val descriptorNonAccessible = descriptorState != null &&
            descriptorState != StorageSourceAccessState.ACCESSIBLE
        val accessAuthorized = scopeValid && root != null && currentAccess != null &&
            !descriptorNonAccessible &&
            currentAccess.accessState == StorageSourceAccessState.ACCESSIBLE.name &&
            currentAccess.coverageGranted &&
            currentAccess.coverageRootDirectoryKey == root.rootDirectoryKey &&
            currentAccess.coverageRequestedScope == root.requestedAccessScope &&
            root.requestedAccessScope == latestSession?.accessScope?.name
        val scanState = currentAccess?.accessState?.let {
            if (it.isEmpty()) null else StorageSourceAccessState.valueOf(it)
        }
        val currentState = when {
            descriptorNonAccessible -> descriptorState
            descriptorState == StorageSourceAccessState.ACCESSIBLE && descriptorLastCheck != null &&
                (currentAccess?.createdAtEpochMillis?.let { descriptorLastCheck >= it } != false) -> descriptorState
            scanState != null -> scanState
            else -> descriptorState
        }
        fun directoryCount(extra: String = ""): Int {
            val session = latestSession ?: return 0
            val requestedRoot = root?.rootDirectoryKey ?: return 0
            if (!scopeValid) return 0
            return countRawDb(
                db,
                "SELECT COUNT(*) FROM directory_index_states d " +
                    "JOIN index_directory_work w ON w.session_id = d.session_id " +
                    "AND w.generation = d.generation AND w.directory_key = d.directory_key " +
                    "WHERE d.session_id = ? AND d.generation = ? " +
                    "AND w.root_directory_key = ? AND w.directory_key = ? " +
                    "AND w.required_traversal = 1 AND w.scope_proven = 1 $extra",
                arrayOf(session.sessionId, session.generation.toString(), requestedRoot, requestedRoot),
            )
        }
        val discovered = directoryCount()
        val enumerated = directoryCount(
            "AND d.state = 'FULLY_SCANNED' AND d.enumeration_quality = 'COMPLETE_FLOW' " +
                "AND w.consistency_class = 'SNAPSHOT_GUARANTEED'",
        )
        val inaccessible = directoryCount(
            "AND d.state IN ('TEMPORARILY_INACCESSIBLE', 'PERMISSION_REVOKED', 'FAILED', 'NEEDS_REVALIDATION')",
        )
        val temporarilyUnavailableDirectories = directoryCount("AND d.state = 'TEMPORARILY_INACCESSIBLE'")
        val unvisited = directoryCount("AND d.state = 'NOT_SCANNED'")
        val rootEnumerated = if (!scopeValid) 0 else latestSession?.let { session ->
            root?.rootDirectoryKey?.let { key ->
                countRawDb(
                    db,
                    "SELECT COUNT(*) FROM directory_index_states d " +
                        "WHERE d.session_id = ? AND d.generation = ? AND d.directory_key = ? " +
                        "AND d.state = 'FULLY_SCANNED' AND d.enumeration_quality = 'COMPLETE_FLOW'",
                    arrayOf(session.sessionId, session.generation.toString(), key),
                )
            }
        } ?: 0
        val observed = if (!scopeValid) 0 else latestSession?.let { session ->
            countRawDb(
                db,
                "SELECT COUNT(*) FROM index_observations o " +
                    "JOIN index_directory_work w ON w.session_id = o.session_id " +
                    "AND w.generation = o.generation AND w.directory_key = o.directory_key " +
                    "WHERE o.session_id = ? AND o.generation = ? " +
                    "AND w.root_directory_key = ? AND w.directory_key = ? " +
                    "AND w.required_traversal = 1 AND w.scope_proven = 1",
                arrayOf(
                    session.sessionId,
                    session.generation.toString(),
                    root?.rootDirectoryKey,
                    root?.rootDirectoryKey,
                ),
            )
        } ?: 0
        val files = latestSession?.let { session ->
            if (!scopeValid) 0 else {
                val requestedRoot = root?.rootDirectoryKey ?: return@let 0
                countDb(
                    db,
                    NexusDatabase.TABLE_INDEXED_FILES,
                    "provider_id = ? AND source_id = ? AND last_session_id = ? " +
                        "AND last_session_generation = ? AND parent_directory_key = ?",
                    arrayOf(
                        providerId,
                        sourceId,
                        session.sessionId,
                        session.generation.toString(),
                        requestedRoot,
                    ),
                )
            }
        } ?: 0
        val incomplete = latestSession?.let { session ->
            if (!scopeValid) 0 else {
                val requestedRoot = root?.rootDirectoryKey ?: return@let 0
                countDb(
                    db,
                    NexusDatabase.TABLE_INDEXED_FILES,
                    "provider_id = ? AND source_id = ? AND last_session_id = ? " +
                        "AND last_session_generation = ? AND parent_directory_key = ? AND incomplete_metadata = 1",
                    arrayOf(
                        providerId,
                        sourceId,
                        session.sessionId,
                        session.generation.toString(),
                        requestedRoot,
                    ),
                )
            }
        } ?: 0
        val partiallyAccessible = scope == CoverageAccessScope.SELECTED ||
            scope == CoverageAccessScope.SINGLE_DOCUMENT ||
            scope == CoverageAccessScope.TREE_SUBTREE
        val temporarilyUnavailable = currentState == StorageSourceAccessState.TEMPORARILY_UNAVAILABLE ||
            descriptorState == StorageSourceAccessState.TEMPORARILY_UNAVAILABLE ||
            temporarilyUnavailableDirectories > 0
        val unvisitedState = when {
            latestSession != null && !scopeValid && scopeInitialization == NexusDatabaseSchema6.SCOPE_UNSCOPED ->
                UnvisitedAreaState.NOT_REQUESTED
            latestSession != null && !scopeValid -> UnvisitedAreaState.UNKNOWN
            temporarilyUnavailable -> UnvisitedAreaState.TEMPORARILY_UNAVAILABLE
            partiallyAccessible -> UnvisitedAreaState.PERMISSION_LIMITED
            unvisited > 0 -> UnvisitedAreaState.NOT_INDEXED
            discovered == 0 -> UnvisitedAreaState.NOT_REQUESTED
            else -> UnvisitedAreaState.UNKNOWN
        }
        return IndexCoverage(
            providerId = providerId,
            sourceId = sourceId,
            accessScope = scope,
            sourceRegistered = descriptorState != null,
            sourceAccessible = currentState == StorageSourceAccessState.ACCESSIBLE &&
                !descriptorNonAccessible && (latestSession == null || accessAuthorized),
            partiallyAccessible = partiallyAccessible,
            directoriesDiscovered = discovered,
            directoriesEnumerated = enumerated,
            directoriesInaccessible = inaccessible,
            itemsObserved = observed,
            uniqueItemsIndexed = files,
            itemsWithIncompleteMetadata = incomplete,
            unvisitedDirectoryCount = unvisited,
            temporarilyUnavailable = temporarilyUnavailable,
            unvisitedAreaState = unvisitedState,
            scopedEnumerationComplete = accessAuthorized && !descriptorNonAccessible &&
                rootEnumerated == 1 && discovered > 0 && enumerated == discovered &&
                inaccessible == 0 && unvisited == 0,
            scanAccessState = scanState,
            descriptorAccessState = descriptorState,
            currentAccessState = currentState,
            liveAuthorizationVerified = false,
        )
    }

    private fun activeSessionForWriteDb(
        db: SQLiteDatabase,
        sessionId: String,
        generation: Long,
        ownership: IndexWriteOwnership?,
    ): IndexSession {
        val session = findSessionDb(db, sessionId) ?: throw FileIndexException.StaleSession(sessionId)
        if (session.state != IndexSessionState.RUNNING || session.generation != generation) {
            throw FileIndexException.StaleSession(sessionId)
        }
        val expected = ownership
            ?: throw FileIndexException.InvalidState("schema-4 ownership required")
        val current = session.ownership
            ?: throw FileIndexException.StaleSession(sessionId)
        val databaseNow = databaseNowMs(db)
        val leaseExpires = current.leaseExpiresAtEpochMillis
        if (current.fencingToken != expected.sessionFencingToken ||
            current.ownerId != expected.ownerId ||
            leaseExpires == null || databaseNow >= leaseExpires
        ) {
            throw FileIndexException.StaleSession(sessionId)
        }
        val runtime = findRuntimeDb(db, session.providerId, session.sourceId)
        if (runtime?.activeSessionId != sessionId || runtime.generation != generation ||
            runtime.fencingToken != current.fencingToken
        ) {
            throw FileIndexException.StaleSession(sessionId)
        }
        return session
    }

    private fun requireDirectoryScope(directory: DirectoryIdentity, session: IndexSession) {
        if (directory.providerId != session.providerId || directory.sourceId != session.sourceId) {
            throw FileIndexException.InvalidDirectoryIdentity("source scope mismatch")
        }
    }

    private fun requireSupported(versions: IndexSchemaVersions) {
        if (versions.identity != com.nexus.core.models.FILE_IDENTITY_SCHEMA_VERSION ||
            versions.directory != com.nexus.core.models.DIRECTORY_IDENTITY_SCHEMA_VERSION ||
            versions.session != com.nexus.core.models.INDEX_SESSION_SCHEMA_VERSION
        ) {
            throw FileIndexException.InvalidState("unsupported index schema version")
        }
    }

    private fun findSessionDb(db: SQLiteDatabase, sessionId: String): IndexSession? =
        db.query(
            NexusDatabase.TABLE_INDEX_SESSIONS,
            null,
            "${c.SESSION_ID} = ?",
            arrayOf(sessionId),
            null,
            null,
            null,
            "1",
        ).use { cursor -> if (cursor.moveToFirst()) c.sessionFromCursor(cursor) else null }

    private fun requireSessionDb(db: SQLiteDatabase, sessionId: String): IndexSession =
        findSessionDb(db, sessionId) ?: throw FileIndexException.NotFound("session")

    private fun findActiveSessionDb(
        db: SQLiteDatabase,
        providerId: String,
        sourceId: String,
    ): IndexSession? = db.query(
        NexusDatabase.TABLE_INDEX_SESSIONS,
        null,
        "${c.PROVIDER_ID} = ? AND ${c.SOURCE_ID} = ? AND ${c.STATE} = 'RUNNING'",
        arrayOf(providerId, sourceId),
        null,
        null,
        null,
        "1",
    ).use { cursor -> if (cursor.moveToFirst()) c.sessionFromCursor(cursor) else null }

    private fun latestSessionDb(
        db: SQLiteDatabase,
        providerId: String,
        sourceId: String,
    ): IndexSession? = db.query(
        NexusDatabase.TABLE_INDEX_SESSIONS,
        null,
        "${c.PROVIDER_ID} = ? AND ${c.SOURCE_ID} = ?",
        arrayOf(providerId, sourceId),
        null,
        null,
        "${c.GENERATION} DESC",
        "1",
    ).use { cursor -> if (cursor.moveToFirst()) c.sessionFromCursor(cursor) else null }

    private fun findDirectoryDb(
        db: SQLiteDatabase,
        providerId: String,
        sourceId: String,
        directoryKey: String,
    ): DirectoryIndexState? = db.query(
        NexusDatabase.TABLE_DIRECTORY_INDEX_STATES,
        null,
        "${c.PROVIDER_ID} = ? AND ${c.SOURCE_ID} = ? AND ${c.DIRECTORY_KEY} = ?",
        arrayOf(providerId, sourceId, directoryKey),
        null,
        null,
        null,
        "1",
    ).use { cursor -> if (cursor.moveToFirst()) c.directoryFromCursor(cursor) else null }

    private fun directoryStatesForSessionDb(
        db: SQLiteDatabase,
        session: IndexSession,
    ): List<DirectoryIndexState> = db.query(
        NexusDatabase.TABLE_DIRECTORY_INDEX_STATES,
        null,
        "${c.SESSION_ID} = ? AND ${c.GENERATION} = ?",
        arrayOf(session.sessionId, session.generation.toString()),
        null,
        null,
        null,
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(c.directoryFromCursor(cursor))
        }
    }

    private fun findFileDb(db: SQLiteDatabase, recordId: String): IndexedFile? = db.query(
        NexusDatabase.TABLE_INDEXED_FILES,
        null,
        "${c.RECORD_ID} = ?",
        arrayOf(recordId),
        null,
        null,
        null,
        "1",
    ).use { cursor -> if (cursor.moveToFirst()) c.fileFromCursor(cursor) else null }

    private fun findFileByIdentityDb(
        db: SQLiteDatabase,
        session: IndexSession,
        identityKey: String,
    ): IndexedFile? = db.query(
        NexusDatabase.TABLE_INDEXED_FILES,
        null,
        "${c.PROVIDER_ID} = ? AND ${c.SOURCE_ID} = ? AND ${c.PROVIDER_IDENTITY_KEY} = ?",
        arrayOf(session.providerId, session.sourceId, identityKey),
        null,
        null,
        null,
        "1",
    ).use { cursor -> if (cursor.moveToFirst()) c.fileFromCursor(cursor) else null }

    private fun findFileByLocationDb(
        db: SQLiteDatabase,
        providerId: String,
        sourceId: String,
        locationKey: String,
    ): IndexedFile? = db.query(
        NexusDatabase.TABLE_INDEXED_FILES,
        null,
        "${c.PROVIDER_ID} = ? AND ${c.SOURCE_ID} = ? AND ${c.CURRENT_LOCATION_KEY} = ?",
        arrayOf(providerId, sourceId, locationKey),
        null,
        null,
        null,
        "1",
    ).use { cursor -> if (cursor.moveToFirst()) c.fileFromCursor(cursor) else null }

    private fun findObservationDb(
        db: SQLiteDatabase,
        observationId: String,
    ): ObservationRow? = db.query(
        NexusDatabase.TABLE_INDEX_OBSERVATIONS,
        null,
        "${c.OBSERVATION_ID} = ?",
        arrayOf(observationId),
        null,
        null,
        null,
        "1",
    ).use { cursor ->
        if (!cursor.moveToFirst()) {
            null
        } else {
            ObservationRow(
                observationId = cursor.getString(cursor.getColumnIndexOrThrow(c.OBSERVATION_ID)),
                sessionId = cursor.getString(cursor.getColumnIndexOrThrow(c.SESSION_ID)),
                generation = cursor.getLong(cursor.getColumnIndexOrThrow(c.GENERATION)),
                directoryKey = cursor.getString(cursor.getColumnIndexOrThrow(c.DIRECTORY_KEY)),
                pageIndex = cursor.getInt(cursor.getColumnIndexOrThrow(c.PAGE_INDEX)),
                rowIndex = cursor.getInt(cursor.getColumnIndexOrThrow(c.ROW_INDEX)),
                recordId = cursor.nullableString(c.RECORD_ID),
                providerIdentityKey = cursor.nullableString(c.PROVIDER_IDENTITY_KEY),
                locatorKind = cursor.nullableString(c.LOCATOR_KIND),
                locatorProviderDocumentId = cursor.nullableString(c.LOCATOR_PROVIDER_DOCUMENT_ID),
                locatorOpaqueValue = cursor.nullableString(c.LOCATOR_OPAQUE_VALUE),
                volumeId = cursor.nullableString(c.VOLUME_ID),
                observedAt = cursor.getLong(cursor.getColumnIndexOrThrow(c.OBSERVED_AT)),
            )
        }
    }

    private fun findPageCommitDb(db: SQLiteDatabase, commitId: String): PageCommitRow? =
        db.query(
            NexusDatabase.TABLE_INDEX_PAGE_COMMITS,
            null,
            "${c.COMMIT_ID} = ?",
            arrayOf(commitId),
            null,
            null,
            null,
            "1",
        ).use { cursor ->
            if (!cursor.moveToFirst()) {
                null
            } else {
                PageCommitRow(
                    commitId = cursor.getString(cursor.getColumnIndexOrThrow(c.COMMIT_ID)),
                    sessionId = cursor.getString(cursor.getColumnIndexOrThrow(c.SESSION_ID)),
                    generation = cursor.getLong(cursor.getColumnIndexOrThrow(c.GENERATION)),
                    directoryKey = cursor.getString(cursor.getColumnIndexOrThrow(c.DIRECTORY_KEY)),
                    pageIndex = cursor.getInt(cursor.getColumnIndexOrThrow(c.PAGE_INDEX)),
                    pageToken = cursor.nullableString(c.PAGE_TOKEN),
                    nextPageToken = cursor.nullableString(c.NEXT_PAGE_TOKEN),
                    tokenVersion = cursor.getInt(cursor.getColumnIndexOrThrow(c.TOKEN_VERSION)),
                    attemptId = cursor.nullableString("attempt_id"),
                    workId = cursor.nullableString("work_id"),
                    enumerationId = cursor.nullableString("enumeration_id"),
                    directoryIdentityKind = cursor.nullableString("directory_identity_kind")?.let {
                        DirectoryIdentityKind.valueOf(it)
                    },
                    providerDirectoryId = cursor.nullableString("provider_directory_id"),
                    volumeId = cursor.nullableString("volume_id"),
                    directorySchemaVersion = cursor.nullableString("directory_schema_version")?.toInt(),
                    inputToken = cursor.nullableString("input_token"),
                    inputTokenVersion = cursor.nullableString("input_token_version")?.toInt(),
                    pageSize = cursor.nullableString("page_size")?.toInt(),
                    payloadHash = cursor.nullableString("payload_hash"),
                    canonicalSerializationVersion = cursor.nullableString(
                        "canonical_serialization_version",
                    )?.toInt(),
                    sessionFencingToken = cursor.nullableString("session_fencing_token")?.toLong(),
                    claimFencingToken = cursor.nullableString("claim_fencing_token")?.toLong(),
                    accessRevision = cursor.nullableString("access_revision")?.toLong(),
                )
            }
        }

    private fun pageCommitMatchesDb(
        db: SQLiteDatabase,
        commit: IndexPageCommit,
        row: PageCommitRow,
    ): Boolean {
        if (row.sessionId != commit.sessionId || row.generation != commit.generation ||
            row.directoryKey != commit.directory.directoryKey || row.pageIndex != commit.pageIndex ||
            row.pageToken != commit.pageToken || row.nextPageToken != commit.nextPageToken ||
            row.tokenVersion != commit.tokenVersion
        ) {
            return false
        }
        if (row.attemptId != null) {
            val ownership = commit.ownership ?: return false
            val attempt = requirePageAttemptDb(db, row.attemptId)
            if (attempt.state != "COMMITTED" || attempt.workId != row.workId ||
                attempt.enumerationId != row.enumerationId || attempt.pageIndex != row.pageIndex ||
                attempt.inputToken != row.inputToken ||
                attempt.inputTokenVersion != row.inputTokenVersion ||
                attempt.pageSize != row.pageSize || attempt.payloadHash != row.payloadHash ||
                attempt.canonicalSerializationVersion != row.canonicalSerializationVersion ||
                attempt.sessionFencingToken != row.sessionFencingToken ||
                attempt.claimFencingToken != row.claimFencingToken ||
                attempt.accessRevision != row.accessRevision ||
                row.pageSize != commit.pageSize || row.inputToken != commit.pageToken ||
                row.inputTokenVersion != commit.tokenVersion ||
                row.payloadHash != canonicalMetadataPageHash(commit) ||
                row.canonicalSerializationVersion != CANONICAL_METADATA_PAGE_SERIALIZATION_VERSION ||
                ownership.sessionFencingToken != row.sessionFencingToken ||
                ownership.claimFencingToken != row.claimFencingToken ||
                ownership.attemptId != row.attemptId ||
                ownership.accessRevision != row.accessRevision
            ) return false
        }
        val selection = if (row.attemptId == null) {
            "${c.SESSION_ID} = ? AND ${c.DIRECTORY_KEY} = ? AND ${c.PAGE_INDEX} = ?"
        } else {
            "attempt_id = ?"
        }
        val args = if (row.attemptId == null) {
            arrayOf(commit.sessionId, commit.directory.directoryKey, commit.pageIndex.toString())
        } else {
            arrayOf(row.attemptId)
        }
        val observationIds = db.query(
            NexusDatabase.TABLE_INDEX_OBSERVATIONS,
            arrayOf(c.OBSERVATION_ID),
            selection,
            args,
            null,
            null,
            "${c.ROW_INDEX} ASC",
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.getString(0))
            }
        }
        val orderedObservations = commit.observations.sortedBy { it.rowIndex }
        if (observationIds != orderedObservations.map { it.observationId }) return false
        orderedObservations.forEach { observation ->
            val observationRow = findObservationDb(db, observation.observationId) ?: return false
            if (!observationRow.matches(commit, observation)) return false
        }
        return true
    }

    private fun pageCommitResultDb(
        db: SQLiteDatabase,
        commit: IndexPageCommit,
    ): IndexPageCommitResult {
        val session = requireSessionDb(db, commit.sessionId)
        val directory = findDirectoryDb(
            db,
            session.providerId,
            session.sourceId,
            commit.directory.directoryKey!!,
        ) ?: throw FileIndexException.NotFound("directory state")
        val attemptId = findPageCommitDb(db, commit.commitId)?.attemptId
        val inserted = observationCountDb(db, commit, "NEW", attemptId)
        val updated = observationCountDb(db, commit, "MATCHED", attemptId) +
            observationCountDb(db, commit, "MOVED", attemptId)
        val conflicts = observationCountDb(db, commit, "CONFLICT", attemptId)
        return IndexPageCommitResult(
            session = session,
            directoryState = directory,
            inserted = inserted,
            updated = updated,
            conflicts = conflicts,
            ownership = commit.ownership,
        )
    }

    private fun observationCountDb(
        db: SQLiteDatabase,
        commit: IndexPageCommit,
        disposition: String,
        attemptId: String? = null,
    ): Int {
        val selection = if (attemptId == null) {
            "session_id = ? AND directory_key = ? AND page_index = ? AND disposition = ?"
        } else {
            "attempt_id = ? AND disposition = ?"
        }
        val args = if (attemptId == null) {
            arrayOf(
                commit.sessionId,
                commit.directory.directoryKey,
                commit.pageIndex.toString(),
                disposition,
            )
        } else {
            arrayOf(attemptId, disposition)
        }
        return countRawDb(db, "SELECT COUNT(*) FROM index_observations WHERE $selection", args)
    }

    private fun insertObservationDb(
        db: SQLiteDatabase,
        commit: IndexPageCommit,
        observation: IndexObservation,
        recordId: String?,
        disposition: String,
        prepared: PreparedAttempt? = null,
    ) {
        val values = c.observationValues(
            observation = observation,
            sessionId = commit.sessionId,
            generation = commit.generation,
            directoryKey = commit.directory.directoryKey!!,
            pageIndex = commit.pageIndex,
            recordId = recordId,
            disposition = disposition,
        )
        if (prepared != null) {
            values.put("attempt_id", prepared.attemptId)
            values.put("work_id", prepared.workId)
            values.put("enumeration_id", prepared.enumerationId)
        }
        db.insertOrThrow(NexusDatabase.TABLE_INDEX_OBSERVATIONS, null, values)
    }

    private fun recordConflictDb(
        db: SQLiteDatabase,
        commit: IndexPageCommit,
        observation: IndexObservation,
        existingRecordId: String?,
        reason: IndexConflictReason,
    ) {
        val conflict = com.nexus.core.models.IndexIdentityConflict(
            conflictId = idGenerator(),
            sessionId = commit.sessionId,
            generation = commit.generation,
            providerId = commit.directory.providerId,
            sourceId = commit.directory.sourceId,
            observationId = observation.observationId,
            existingRecordId = existingRecordId,
            incomingIdentity = observation.identity,
            incomingLocation = observation.location,
            reason = reason,
            createdAtEpochMillis = clock(),
            state = IndexConflictState.OPEN,
        )
        db.insertOrThrow(NexusDatabase.TABLE_INDEX_IDENTITY_CONFLICTS, null, c.conflictValues(conflict))
    }

    private fun acknowledgeIdentityConflictDb(
        db: SQLiteDatabase,
        request: AcknowledgeIndexConflictRequest,
    ): IndexIdentityConflict {
        val existing = db.query(
            NexusDatabase.TABLE_INDEX_IDENTITY_CONFLICTS,
            null,
            "conflict_id = ?",
            arrayOf(request.conflictId),
            null,
            null,
            null,
            "1",
        ).use { cursor ->
            if (cursor.moveToFirst()) c.conflictFromCursor(cursor) else null
        } ?: throw FileIndexException.NotFound("identity conflict")
        val storedProofId = db.rawQuery(
            "SELECT acknowledgment_proof_id FROM index_identity_conflicts WHERE conflict_id = ?",
            arrayOf(existing.conflictId),
        ).use { cursor ->
            if (!cursor.moveToFirst() || cursor.isNull(0)) null else cursor.getString(0)
        }
        val session = activeSessionForWriteDb(
            db,
            existing.sessionId,
            existing.generation,
            request.ownership,
        )
        if (existing.providerId != session.providerId || existing.sourceId != session.sourceId) {
            throw FileIndexException.StaleSession(session.sessionId)
        }
        val access = requireCurrentAccessDb(db, session)
        val ownership = request.ownership
        if (existing.state == IndexConflictState.ACKNOWLEDGED) {
            if (storedProofId == null) {
                throw FileIndexException.InvalidState("conflict acknowledgment proof is missing")
            }
            val proofExists = countRawDb(
                db,
                "SELECT COUNT(*) FROM index_conflict_acknowledgments WHERE conflict_id = ? " +
                    "AND proof_id = ? AND session_id = ? AND generation = ? " +
                    "AND session_fencing_token = ? AND owner_id = ? AND access_revision = ? " +
                    "AND proof_version = 1 AND evidence_state = 'VERIFIED'",
                arrayOf(
                    existing.conflictId,
                    storedProofId,
                    session.sessionId,
                    session.generation.toString(),
                    session.ownership?.fencingToken.toString(),
                    ownership.ownerId,
                    access.revision.toString(),
                ),
            )
            if (proofExists != 1) {
                throw FileIndexException.InvalidState("conflict acknowledgment proof is invalid")
            }
            return existing
        }
        if (existing.state != IndexConflictState.OPEN || storedProofId != null) {
            throw FileIndexException.InvalidState("identity conflict cannot be acknowledged")
        }
        val proofId = idGenerator()
        db.insertOrThrow(
            NexusDatabase.TABLE_INDEX_CONFLICT_ACKNOWLEDGMENTS,
            null,
            ContentValues().apply {
                put("proof_id", proofId)
                put("conflict_id", existing.conflictId)
                put("session_id", session.sessionId)
                put("generation", session.generation)
                put("owner_id", ownership.ownerId)
                put("session_fencing_token", session.ownership?.fencingToken)
                put("access_revision", access.revision)
                put("proof_version", 1)
                put("evidence_state", NexusDatabaseSchema6.EVIDENCE_VERIFIED)
                put("created_at_epoch_millis", databaseNowMs(db))
            },
        )
        val updated = db.update(
            NexusDatabase.TABLE_INDEX_IDENTITY_CONFLICTS,
            ContentValues().apply {
                put("state", IndexConflictState.ACKNOWLEDGED.name)
                put("acknowledgment_proof_id", proofId)
            },
            "conflict_id = ? AND session_id = ? AND generation = ? " +
                "AND state = 'OPEN' AND acknowledgment_proof_id IS NULL",
            arrayOf(
                existing.conflictId,
                existing.sessionId,
                existing.generation.toString(),
            ),
        )
        if (updated != 1) throw FileIndexException.StaleSession(session.sessionId)
        return db.query(
            NexusDatabase.TABLE_INDEX_IDENTITY_CONFLICTS,
            null,
            "conflict_id = ?",
            arrayOf(existing.conflictId),
            null,
            null,
            null,
            "1",
        ).use { cursor ->
            if (!cursor.moveToFirst()) throw FileIndexException.NotFound("identity conflict")
            c.conflictFromCursor(cursor)
        }
    }

    private fun upsertSessionDb(db: SQLiteDatabase, session: IndexSession) {
        upsertDb(
            db,
            NexusDatabase.TABLE_INDEX_SESSIONS,
            c.sessionValues(session),
            "${c.SESSION_ID} = ?",
            arrayOf(session.sessionId),
        )
    }

    private fun upsertDirectoryDb(db: SQLiteDatabase, state: DirectoryIndexState) {
        upsertDb(
            db,
            NexusDatabase.TABLE_DIRECTORY_INDEX_STATES,
            c.directoryValues(state),
            "${c.PROVIDER_ID} = ? AND ${c.SOURCE_ID} = ? AND ${c.DIRECTORY_KEY} = ?",
            arrayOf(
                state.directory.providerId,
                state.directory.sourceId,
                state.directory.directoryKey,
            ),
        )
    }

    private fun upsertFileDb(db: SQLiteDatabase, file: IndexedFile) {
        upsertDb(
            db,
            NexusDatabase.TABLE_INDEXED_FILES,
            c.fileValues(file),
            "${c.RECORD_ID} = ?",
            arrayOf(file.recordId),
        )
    }

    private fun upsertDb(
        db: SQLiteDatabase,
        table: String,
        values: ContentValues,
        where: String,
        args: Array<out String?>,
    ) {
        val updated = db.update(table, values, where, args)
        if (updated == 0) db.insertOrThrow(table, null, values)
    }

    private fun findRuntimeDb(
        db: SQLiteDatabase,
        providerId: String,
        sourceId: String,
    ): RuntimeRow? = db.query(
        NexusDatabase.TABLE_INDEX_SOURCE_RUNTIME,
        null,
        "${c.PROVIDER_ID} = ? AND ${c.SOURCE_ID} = ?",
        arrayOf(providerId, sourceId),
        null,
        null,
        null,
        "1",
    ).use { cursor ->
        if (!cursor.moveToFirst()) {
            null
        } else {
            RuntimeRow(
                generation = cursor.getLong(cursor.getColumnIndexOrThrow(c.GENERATION)),
                activeSessionId = cursor.nullableString(c.ACTIVE_SESSION_ID),
                fencingToken = cursor.nullableString("fencing_token")?.toLong(),
                updatedAtEpochMillis = cursor.getLong(
                    cursor.getColumnIndexOrThrow(c.UPDATED_AT),
                ),
            )
        }
    }

    private fun maxGenerationDb(db: SQLiteDatabase, providerId: String, sourceId: String): Long =
        db.rawQuery(
            "SELECT COALESCE(MAX(generation), 0) FROM index_sessions WHERE provider_id = ? AND source_id = ?",
            arrayOf(providerId, sourceId),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else 0L }

    private fun sourceAccessStateDb(
        db: SQLiteDatabase,
        providerId: String,
        sourceId: String,
    ): StorageSourceAccessState? = db.query(
        NexusDatabase.TABLE_STORAGE_SOURCES,
        arrayOf("last_access_state"),
        "provider_id = ? AND source_id = ?",
        arrayOf(providerId, sourceId),
        null,
        null,
        null,
        "1",
    ).use { cursor ->
        if (!cursor.moveToFirst()) {
            null
        } else {
            StorageSourceAccessState.valueOf(cursor.getString(0))
        }
    }

    private fun sourceDescriptorLastCheckDb(
        db: SQLiteDatabase,
        providerId: String,
        sourceId: String,
    ): Long? = db.query(
        NexusDatabase.TABLE_STORAGE_SOURCES,
        arrayOf("last_successful_access_check_epoch_millis"),
        "provider_id = ? AND source_id = ?",
        arrayOf(providerId, sourceId),
        null,
        null,
        null,
        "1",
    ).use { cursor ->
        if (!cursor.moveToFirst() || cursor.isNull(0)) null else cursor.getLong(0)
    }

    private fun countDb(
        db: SQLiteDatabase,
        table: String,
        selection: String,
        args: Array<String>,
    ): Int = countRawDb(db, "SELECT COUNT(*) FROM $table WHERE $selection", args)

    private fun countRawDb(
        db: SQLiteDatabase,
        sql: String,
        args: Array<out String?>,
    ): Int = db.rawQuery(sql, args).use { cursor ->
        if (cursor.moveToFirst()) cursor.getInt(0) else 0
    }

    private fun claimDirectoryDb(
        db: SQLiteDatabase,
        request: ClaimDirectoryRequest,
    ): DirectoryWorkClaim {
        val session = activeSessionForWriteDb(
            db,
            request.sessionId,
            request.generation,
            request.ownership,
        )
        val access = requireCurrentAccessDb(db, session)
        val key = request.directory.directoryKey
            ?: throw FileIndexException.InvalidDirectoryIdentity("directory is not resumable")
        val work = findWorkDb(db, session.sessionId, session.generation, key)
            ?: throw FileIndexException.NotFound("directory work")
        if (!work.requiredTraversal || work.terminalOutcome != null || !work.scopeProven ||
            work.directoryKey != access.rootDirectoryKey || work.rootDirectoryKey != access.rootDirectoryKey
        ) {
            throw FileIndexException.InvalidState("directory work is not claimable")
        }
        requireDirectoryScope(request.directory, session)
        if (request.directory.schemaVersion != session.schemaVersions.directory) {
            throw FileIndexException.InvalidDirectoryIdentity("schema version mismatch")
        }
        val databaseNow = databaseNowMs(db)
        val suppliedClaim = request.ownership.claimFencingToken
        if (work.claimOwnerId != null && work.claimLease == null) {
            throw FileIndexException.InvalidState("directory claim lease is missing")
        }
        if (work.claimLease != null && databaseNow < work.claimLease) {
            if (work.claimOwnerId == null) {
                throw FileIndexException.InvalidState("directory claim owner is missing")
            }
            if (suppliedClaim == work.claimFence &&
                request.ownership.ownerId == work.claimOwnerId &&
                (work.activeAttemptId == null || request.ownership.attemptId == work.activeAttemptId)
            ) {
                return DirectoryWorkClaim(
                    work.workId,
                    work.claimFence,
                    work.activeAttemptId,
                    access.revision,
                    work.enumerationId,
                )
            }
            throw FileIndexException.InvalidState("directory is already claimed")
        }
        if (work.claimLease != null && databaseNow >= work.claimLease && suppliedClaim != null) {
            throw FileIndexException.StaleSession(session.sessionId)
        }
        val claimFence = work.claimFence + 1
        if (work.activeAttemptId != null) {
            val superseded = db.update(
                NexusDatabase.TABLE_INDEX_PAGE_ATTEMPTS,
                ContentValues().apply { put("state", "SUPERSEDED") },
                "attempt_id = ? AND state IN ('CREATED', 'RUNNING', 'RECEIVED', 'PREPARED')",
                arrayOf(work.activeAttemptId),
            )
            if (superseded != 1) throw FileIndexException.StaleSession(session.sessionId)
        }
        val values = ContentValues().apply {
            put("claim_owner_id", request.ownership.ownerId)
            put("claim_lease_expires_at_epoch_millis", databaseNow + request.leaseDurationMillis)
            put("claim_fencing_token", claimFence)
            putNull("active_attempt_id")
            put("execution_state", "RUNNING")
            put("access_revision", access.revision)
            put("access_block_reason", "NONE")
            put("updated_at_epoch_millis", databaseNow)
        }
        val updated = db.update(
            NexusDatabase.TABLE_INDEX_DIRECTORY_WORK,
            values,
            "work_id = ? AND claim_fencing_token = ?",
            arrayOf(work.workId, work.claimFence.toString()),
        )
        if (updated != 1) throw FileIndexException.StaleSession(session.sessionId)
        return DirectoryWorkClaim(
            work.workId,
            claimFence,
            null,
            access.revision,
            work.enumerationId,
        )
    }

    private fun createPageAttemptDb(
        db: SQLiteDatabase,
        request: CreatePageAttemptRequest,
    ): IndexPageAttempt {
        val session = activeSessionForWriteDb(
            db,
            request.sessionId,
            request.generation,
            request.ownership,
        )
        val access = requireCurrentAccessDb(db, session)
        val directoryKey = request.directory.directoryKey
            ?: throw FileIndexException.InvalidDirectoryIdentity("directory is not resumable")
        val work = findWorkDb(db, session.sessionId, session.generation, directoryKey)
            ?: throw FileIndexException.NotFound("directory work")
        requireDirectoryScope(request.directory, session)
        if (request.directory.schemaVersion != session.schemaVersions.directory ||
            request.enumerationId != work.enumerationId
        ) {
            throw FileIndexException.InvalidState("enumeration identity mismatch")
        }
        if (!work.requiredTraversal || !work.scopeProven || work.terminalOutcome != null ||
            work.directoryKey != access.rootDirectoryKey || work.rootDirectoryKey != access.rootDirectoryKey ||
            work.accessBlockReason != "NONE"
        ) {
            throw FileIndexException.InvalidState("directory work is not claimable")
        }
        if (work.workId != request.workId || work.claimFence != request.ownership.claimFencingToken ||
            work.claimOwnerId != request.ownership.ownerId || work.accessRevision != access.revision
        ) {
            throw FileIndexException.StaleSession(session.sessionId)
        }
        if (work.claimLease == null || databaseNowMs(db) >= work.claimLease) {
            throw FileIndexException.StaleSession(session.sessionId)
        }
        if (work.activeAttemptId != null) throw FileIndexException.InvalidState("page attempt already active")
        val directory = findDirectoryDb(db, session.providerId, session.sourceId, work.directoryKey)
        val commit = IndexPageCommit(
            commitId = idGenerator(),
            sessionId = session.sessionId,
            generation = session.generation,
            directory = request.directory,
            pageIndex = request.pageIndex,
            observations = request.observations,
            pageToken = request.inputToken,
            nextPageToken = request.nextPageToken,
            tokenVersion = request.inputTokenVersion,
            schemaVersions = session.schemaVersions,
            pageSize = request.pageSize,
            ownership = request.ownership,
        )
        validateCommitIdentity(commit, session)
        validatePagePosition(commit, session, directory)
        val attemptId = idGenerator()
        val payloadHash = canonicalMetadataPageHash(commit)
        val values = ContentValues().apply {
            put("attempt_id", attemptId)
            put("session_id", session.sessionId)
            put("generation", session.generation)
            put("work_id", work.workId)
            put("directory_key", work.directoryKey)
            put("directory_identity_kind", request.directory.kind.name)
            putNullableString("provider_directory_id", request.directory.providerDirectoryId)
            putNullableString("volume_id", request.directory.volumeId)
            put("directory_schema_version", request.directory.schemaVersion)
            put("enumeration_id", work.enumerationId)
            put("page_index", request.pageIndex)
            putNullableString("input_token", request.inputToken)
            put("input_token_version", request.inputTokenVersion)
            put("page_size", request.pageSize)
            put("state", "CREATED")
            put("session_fencing_token", session.ownership?.fencingToken)
            put("claim_fencing_token", work.claimFence)
            put("access_revision", access.revision)
            put("payload_hash", payloadHash)
            put("canonical_serialization_version", CANONICAL_METADATA_PAGE_SERIALIZATION_VERSION)
            put("created_at_epoch_millis", databaseNowMs(db))
            put("updated_at_epoch_millis", databaseNowMs(db))
        }
        db.insertOrThrow(NexusDatabase.TABLE_INDEX_PAGE_ATTEMPTS, null, values)
        val updated = db.update(
            NexusDatabase.TABLE_INDEX_DIRECTORY_WORK,
            ContentValues().apply {
                put("active_attempt_id", attemptId)
                put("updated_at_epoch_millis", databaseNowMs(db))
            },
            "work_id = ? AND active_attempt_id IS NULL",
            arrayOf(work.workId),
        )
        if (updated != 1) throw FileIndexException.StaleSession(session.sessionId)
        return requirePageAttemptDb(db, attemptId)
    }

    private fun requireClaimLeaseDb(
        db: SQLiteDatabase,
        session: IndexSession,
        work: WorkRow,
        ownership: IndexWriteOwnership,
        access: AccessContext,
        attemptId: String? = null,
    ): Long {
        val databaseNow = databaseNowMs(db)
        if (work.claimOwnerId != ownership.ownerId ||
            work.claimFence != ownership.claimFencingToken ||
            work.claimLease == null || databaseNow >= work.claimLease ||
            work.accessRevision != access.revision ||
            (attemptId != null && work.activeAttemptId != attemptId)
        ) {
            throw FileIndexException.StaleSession(session.sessionId)
        }
        return databaseNow
    }

    private fun receivePageAttemptDb(
        db: SQLiteDatabase,
        request: ReceivePageAttemptRequest,
    ): IndexPageAttempt {
        val existing = requirePageAttemptDb(db, request.attemptId)
        val session = activeSessionForWriteDb(
            db,
            existing.sessionId,
            existing.generation,
            request.ownership,
        )
        val access = requireCurrentAccessDb(db, session)
        val work = findWorkByIdDb(db, existing.workId)
            ?: throw FileIndexException.StaleSession(session.sessionId)
        val ownership = request.ownership
        if (existing.sessionFencingToken != session.ownership?.fencingToken ||
            existing.claimFencingToken != request.ownership.claimFencingToken ||
            existing.attemptId != request.ownership.attemptId ||
            existing.accessRevision != access.revision ||
            existing.state !in setOf("CREATED", "RUNNING", "RECEIVED", "PREPARED") ||
            work.sessionId != session.sessionId || work.generation != session.generation ||
            work.directoryKey != existing.directoryKey || work.enumerationId != existing.enumerationId ||
            work.directoryIdentityKind != existing.directoryIdentityKind ||
            work.providerDirectoryId != existing.providerDirectoryId ||
            work.volumeId != existing.volumeId ||
            work.directorySchemaVersion != existing.directorySchemaVersion ||
            work.activeAttemptId != existing.attemptId
        ) {
            throw FileIndexException.StaleSession(session.sessionId)
        }
        val databaseNow = requireClaimLeaseDb(db, session, work, ownership, access, existing.attemptId)
        val updated = db.update(
            NexusDatabase.TABLE_INDEX_PAGE_ATTEMPTS,
            ContentValues().apply {
                put("state", "RECEIVED")
                put("updated_at_epoch_millis", databaseNow)
            },
            "attempt_id = ? AND state = ? AND EXISTS (" +
                "SELECT 1 FROM index_directory_work w WHERE w.work_id = ? " +
                "AND w.active_attempt_id = ? AND w.claim_owner_id = ? " +
                "AND w.claim_fencing_token = ? AND w.claim_lease_expires_at_epoch_millis > ? " +
                "AND w.access_revision = ?)",
            arrayOf(
                existing.attemptId,
                existing.state,
                work.workId,
                existing.attemptId,
                ownership.ownerId,
                ownership.claimFencingToken.toString(),
                databaseNow.toString(),
                access.revision.toString(),
            ),
        )
        if (updated != 1) throw FileIndexException.StaleSession(session.sessionId)
        return requirePageAttemptDb(db, existing.attemptId)
    }

    private fun requirePageAttemptDb(db: SQLiteDatabase, attemptId: String): IndexPageAttempt {
        return db.query(
            NexusDatabase.TABLE_INDEX_PAGE_ATTEMPTS,
            null,
            "attempt_id = ?",
            arrayOf(attemptId),
            null,
            null,
            null,
            "1",
        ).use { cursor ->
            if (!cursor.moveToFirst()) throw FileIndexException.NotFound("page attempt")
            IndexPageAttempt(
                attemptId = cursor.getString(cursor.getColumnIndexOrThrow("attempt_id")),
                sessionId = cursor.getString(cursor.getColumnIndexOrThrow("session_id")),
                generation = cursor.getLong(cursor.getColumnIndexOrThrow("generation")),
                workId = cursor.getString(cursor.getColumnIndexOrThrow("work_id")),
                directoryKey = cursor.getString(cursor.getColumnIndexOrThrow("directory_key")),
                enumerationId = cursor.getString(cursor.getColumnIndexOrThrow("enumeration_id")),
                pageIndex = cursor.getInt(cursor.getColumnIndexOrThrow("page_index")),
                inputToken = cursor.nullableString("input_token"),
                inputTokenVersion = cursor.getInt(cursor.getColumnIndexOrThrow("input_token_version")),
                pageSize = cursor.getInt(cursor.getColumnIndexOrThrow("page_size")),
                state = cursor.getString(cursor.getColumnIndexOrThrow("state")),
                sessionFencingToken = cursor.getLong(cursor.getColumnIndexOrThrow("session_fencing_token")),
                claimFencingToken = cursor.getLong(cursor.getColumnIndexOrThrow("claim_fencing_token")),
                accessRevision = cursor.getLong(cursor.getColumnIndexOrThrow("access_revision")),
                payloadHash = cursor.getString(cursor.getColumnIndexOrThrow("payload_hash")),
                canonicalSerializationVersion = cursor.getInt(
                    cursor.getColumnIndexOrThrow("canonical_serialization_version"),
                ),
                directoryIdentityKind = cursor.nullableString("directory_identity_kind")?.let {
                    DirectoryIdentityKind.valueOf(it)
                },
                providerDirectoryId = cursor.nullableString("provider_directory_id"),
                volumeId = cursor.nullableString("volume_id"),
                directorySchemaVersion = cursor.nullableString("directory_schema_version")?.toInt(),
            )
        }
    }

    private fun preparePageAttemptDb(
        db: SQLiteDatabase,
        commit: IndexPageCommit,
        session: IndexSession,
        access: AccessContext,
    ): PreparedAttempt {
        val key = commit.directory.directoryKey!!
        val work = findWorkDb(db, session.sessionId, session.generation, key)
            ?: throw FileIndexException.NotFound("directory work")
        if (!work.requiredTraversal || work.terminalOutcome != null || !work.scopeProven ||
            work.directoryKey != access.rootDirectoryKey || work.rootDirectoryKey != access.rootDirectoryKey ||
            work.accessBlockReason != "NONE"
        ) {
            throw FileIndexException.InvalidState("directory work is not claimable")
        }
        val ownership = commit.ownership!!
        if (ownership.attemptId != null) {
            val attemptId = ownership.attemptId
                ?: throw FileIndexException.InvalidState("claim and attempt identity are required")
            val claimFence = ownership.claimFencingToken
                ?: throw FileIndexException.InvalidState("claim and attempt identity are required")
            val attempt = requirePageAttemptDb(db, attemptId)
            if (attempt.workId != work.workId || attempt.directoryKey != key ||
                attempt.enumerationId != work.enumerationId || attempt.pageIndex != commit.pageIndex ||
                work.directoryIdentityKind != attempt.directoryIdentityKind ||
                work.providerDirectoryId != attempt.providerDirectoryId ||
                work.volumeId != attempt.volumeId || work.directorySchemaVersion != attempt.directorySchemaVersion ||
                attempt.inputToken != commit.pageToken ||
                attempt.inputTokenVersion != commit.tokenVersion || attempt.pageSize != commit.pageSize ||
                attempt.sessionFencingToken != session.ownership?.fencingToken ||
                attempt.claimFencingToken != claimFence || attempt.accessRevision != access.revision ||
                attempt.state != "RECEIVED" || work.activeAttemptId != attemptId ||
                work.claimFence != claimFence || work.claimOwnerId != ownership.ownerId ||
                work.accessRevision != access.revision ||
                attempt.directoryIdentityKind != commit.directory.kind ||
                attempt.providerDirectoryId != commit.directory.providerDirectoryId ||
                attempt.volumeId != commit.directory.volumeId ||
                attempt.directorySchemaVersion != commit.directory.schemaVersion ||
                attempt.payloadHash != canonicalMetadataPageHash(commit)
            ) {
                throw FileIndexException.StaleSession(session.sessionId)
            }
            requireClaimLeaseDb(db, session, work, ownership, access, attemptId)
            return PreparedAttempt(
                attempt.attemptId,
                attempt.workId,
                attempt.directoryKey,
                attempt.enumerationId,
                attempt.pageIndex,
                attempt.inputToken,
                attempt.inputTokenVersion,
                attempt.pageSize,
                attempt.payloadHash,
                attempt.sessionFencingToken,
                attempt.claimFencingToken,
                attempt.accessRevision,
            )
        }
        if (work.claimLease != null && databaseNowMs(db) >= work.claimLease) {
            throw FileIndexException.StaleSession(session.sessionId)
        }
        val claim = claimDirectoryDb(
            db,
            ClaimDirectoryRequest(
                sessionId = session.sessionId,
                generation = session.generation,
                directory = commit.directory,
                ownership = ownership,
            ),
        )
        val attemptOwnership = ownership.copy(
            claimFencingToken = claim.claimFencingToken,
            accessRevision = claim.accessRevision,
        )
        val attempt = createPageAttemptDb(
            db,
            CreatePageAttemptRequest(
                sessionId = session.sessionId,
                generation = session.generation,
                workId = claim.workId,
                directory = commit.directory,
                enumerationId = claim.enumerationId,
                pageIndex = commit.pageIndex,
                inputToken = commit.pageToken,
                inputTokenVersion = commit.tokenVersion,
                pageSize = commit.pageSize,
                ownership = attemptOwnership,
                observations = commit.observations,
                nextPageToken = commit.nextPageToken,
            ),
        )
        val received = receivePageAttemptDb(
            db,
            ReceivePageAttemptRequest(
                attemptId = attempt.attemptId,
                ownership = attemptOwnership.copy(attemptId = attempt.attemptId),
            ),
        )
        return PreparedAttempt(
            received.attemptId,
            received.workId,
            received.directoryKey,
            received.enumerationId,
            received.pageIndex,
            received.inputToken,
            received.inputTokenVersion,
            received.pageSize,
            received.payloadHash,
            received.sessionFencingToken,
            received.claimFencingToken,
            received.accessRevision,
        )
    }

    private fun schema4PageCommitValues(
        commit: IndexPageCommit,
        prepared: PreparedAttempt,
        now: Long,
    ): ContentValues = c.pageCommitValues(
        commitId = commit.commitId,
        sessionId = commit.sessionId,
        generation = commit.generation,
        directoryKey = prepared.directoryKey,
        pageIndex = commit.pageIndex,
        pageToken = commit.pageToken,
        nextPageToken = commit.nextPageToken,
        tokenVersion = commit.tokenVersion,
        committedAt = now,
    ).apply {
        put("attempt_id", prepared.attemptId)
        put("work_id", prepared.workId)
        put("directory_identity_kind", commit.directory.kind.name)
        putNullableString("provider_directory_id", commit.directory.providerDirectoryId)
        putNullableString("volume_id", commit.directory.volumeId)
        put("directory_schema_version", commit.directory.schemaVersion)
        put("enumeration_id", prepared.enumerationId)
        putNullableString("input_token", prepared.inputToken)
        put("input_token_version", prepared.inputTokenVersion)
        put("page_size", prepared.pageSize)
        put("payload_hash", prepared.payloadHash)
        put("canonical_serialization_version", CANONICAL_METADATA_PAGE_SERIALIZATION_VERSION)
        put("session_fencing_token", prepared.sessionFencingToken)
        put("claim_fencing_token", prepared.claimFencingToken)
        put("access_revision", prepared.accessRevision)
    }

    private fun markAttemptCommittedDb(
        db: SQLiteDatabase,
        session: IndexSession,
        commit: IndexPageCommit,
        prepared: PreparedAttempt,
    ) {
        val work = findWorkByIdDb(db, prepared.workId)
            ?: throw FileIndexException.StaleSession(session.sessionId)
        val ownership = commit.ownership ?: throw FileIndexException.InvalidState("ownership required")
        val claimOwnership = ownership.copy(
            claimFencingToken = prepared.claimFencingToken,
            attemptId = prepared.attemptId,
            accessRevision = prepared.accessRevision,
        )
        val access = requireCurrentAccessDb(db, session)
        val databaseNow = requireClaimLeaseDb(
            db,
            session,
            work,
            claimOwnership,
            access,
            prepared.attemptId,
        )
        val updated = db.update(
            NexusDatabase.TABLE_INDEX_PAGE_ATTEMPTS,
            ContentValues().apply {
                put("state", "COMMITTED")
                put("updated_at_epoch_millis", databaseNow)
            },
            "attempt_id = ? AND state = 'RECEIVED' AND EXISTS (" +
                "SELECT 1 FROM index_directory_work w WHERE w.work_id = ? " +
                "AND w.active_attempt_id = ? AND w.claim_owner_id = ? " +
                "AND w.claim_fencing_token = ? AND w.claim_lease_expires_at_epoch_millis > ? " +
                "AND w.access_revision = ?)",
            arrayOf(
                prepared.attemptId,
                prepared.workId,
                prepared.attemptId,
                ownership.ownerId,
                prepared.claimFencingToken.toString(),
                databaseNow.toString(),
                prepared.accessRevision.toString(),
            ),
        )
        if (updated != 1) throw FileIndexException.StaleSession(session.sessionId)
    }

    private fun validatePageChainDb(
        db: SQLiteDatabase,
        commit: IndexPageCommit,
        session: IndexSession,
        prepared: PreparedAttempt,
    ) {
        val invalidRows = countRawDb(
            db,
            "SELECT COUNT(*) FROM index_page_commits c " +
                "LEFT JOIN index_page_attempts a ON a.attempt_id = c.attempt_id " +
                "JOIN index_directory_work w ON w.work_id = c.work_id " +
                "AND w.session_id = c.session_id AND w.generation = c.generation " +
                "WHERE c.session_id = ? AND c.generation = ? AND c.work_id = ? " +
                "AND c.enumeration_id = ? AND (" +
                "c.canonical_serialization_version IS NULL OR c.canonical_serialization_version != 2 OR " +
                "a.attempt_id IS NULL OR a.state != 'COMMITTED' OR " +
                "a.canonical_serialization_version IS NULL OR a.canonical_serialization_version != 2 OR " +
                "a.input_token IS NOT c.input_token OR c.input_token IS NOT c.page_token OR " +
                "a.input_token_version != c.token_version OR a.page_size != c.page_size OR " +
                "a.payload_hash != c.payload_hash OR a.session_fencing_token != c.session_fencing_token OR " +
                "a.claim_fencing_token != c.claim_fencing_token OR a.access_revision != c.access_revision OR " +
                "a.directory_identity_kind IS NOT c.directory_identity_kind OR " +
                "a.provider_directory_id IS NOT c.provider_directory_id OR " +
                "a.volume_id IS NOT c.volume_id OR " +
                "a.directory_schema_version != c.directory_schema_version OR " +
                "c.directory_identity_kind IS NOT w.directory_identity_kind OR " +
                "c.provider_directory_id IS NOT w.provider_directory_id OR " +
                "c.volume_id IS NOT w.volume_id OR c.directory_schema_version != w.directory_schema_version OR " +
                "c.directory_key != w.directory_key OR " +
                "c.session_fencing_token IS NULL OR c.claim_fencing_token IS NULL OR c.access_revision IS NULL)",
            arrayOf(
                session.sessionId,
                session.generation.toString(),
                prepared.workId,
                prepared.enumerationId,
            ),
        )
        if (invalidRows != 0) throw FileIndexException.InvalidState("incompatible page chain")
        val rows = db.rawQuery(
            "SELECT page_index, page_token, next_page_token, token_version, page_size " +
                "FROM index_page_commits WHERE session_id = ? AND generation = ? " +
                "AND work_id = ? AND enumeration_id = ? ORDER BY page_index",
            arrayOf(
                session.sessionId,
                session.generation.toString(),
                prepared.workId,
                prepared.enumerationId,
            ),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        ChainRow(
                            cursor.getInt(0),
                            if (cursor.isNull(1)) null else cursor.getString(1),
                            if (cursor.isNull(2)) null else cursor.getString(2),
                            cursor.getInt(3),
                            cursor.getInt(4),
                        ),
                    )
                }
            }
        }
        rows.forEachIndexed { index, row ->
            if (row.pageIndex != index || row.tokenVersion != commit.tokenVersion ||
                row.pageSize != commit.pageSize || (index == 0 && row.pageToken != null)
            ) {
                throw FileIndexException.InvalidState("incompatible page chain")
            }
            if (index > 0 && (row.pageToken == null || rows[index - 1].nextPageToken == null ||
                rows[index - 1].nextPageToken != row.pageToken)
            ) {
                throw FileIndexException.InvalidState("broken page chain")
            }
        }
        if (rows.isEmpty() && commit.pageIndex != 0) {
            throw FileIndexException.InvalidState("page chain does not start at zero")
        }
        if (rows.isNotEmpty() && commit.pageIndex != rows.last().pageIndex + 1) {
            throw FileIndexException.InvalidState("page index is not sequential")
        }
        if (rows.isNotEmpty() && rows.last().nextPageToken == null) {
            throw FileIndexException.InvalidState("enumeration is already terminal")
        }
        if (rows.isNotEmpty() && rows.last().nextPageToken != commit.pageToken) {
            throw FileIndexException.IncompatibleResume("page token mismatch")
        }
        if (commit.pageIndex == 0 && commit.pageToken != null) {
            throw FileIndexException.IncompatibleResume("initial page has a token")
        }
    }

    private fun updateWorkAfterPageDb(
        db: SQLiteDatabase,
        session: IndexSession,
        commit: IndexPageCommit,
        prepared: PreparedAttempt,
        now: Long,
    ) {
        val updated = db.update(
            NexusDatabase.TABLE_INDEX_DIRECTORY_WORK,
            ContentValues().apply {
                putNull("active_attempt_id")
                put("last_committed_page_index", commit.pageIndex)
                put("execution_state", if (commit.nextPageToken == null) "PARTIALLY_COMPLETED" else "RUNNING")
                put("access_revision", prepared.accessRevision)
                put("updated_at_epoch_millis", now)
            },
            "work_id = ? AND active_attempt_id = ? AND claim_owner_id = ? " +
                "AND claim_fencing_token = ? AND claim_lease_expires_at_epoch_millis > ? " +
                "AND access_revision = ?",
            arrayOf(
                prepared.workId,
                prepared.attemptId,
                commit.ownership?.ownerId,
                prepared.claimFencingToken.toString(),
                databaseNowMs(db).toString(),
                prepared.accessRevision.toString(),
            ),
        )
        if (updated != 1) throw FileIndexException.StaleSession(session.sessionId)
    }

    private fun canonicalMetadataPageHash(commit: IndexPageCommit): String {
        val canonical = StringBuilder()
        fun field(value: String?) {
            if (value == null) {
                canonical.append("N;")
            } else {
                val encoded = value.toByteArray(Charsets.UTF_8)
                canonical.append(encoded.size).append(':').append(value).append(';')
            }
        }
        fun number(value: Long?) {
            if (value == null) canonical.append("N;") else canonical.append(value).append(';')
        }
        fun directory(value: DirectoryIdentity) {
            field(value.providerId)
            field(value.sourceId)
            field(value.volumeId)
            field(value.providerDirectoryId)
            field(value.kind.name)
            number(value.schemaVersion.toLong())
            field(value.directoryKey)
        }
        fun identity(value: FileIdentity) {
            field(value.providerId)
            field(value.sourceId)
            field(value.volumeId)
            field(value.providerDocumentId)
            field(value.kind.name)
            number(value.schemaVersion.toLong())
            field(value.providerIdentityKey)
        }
        field("metadata-page-v2")
        number(CANONICAL_METADATA_PAGE_SERIALIZATION_VERSION.toLong())
        field(commit.sessionId)
        number(commit.generation)
        directory(commit.directory)
        number(commit.schemaVersions.identity.toLong())
        number(commit.schemaVersions.directory.toLong())
        number(commit.schemaVersions.session.toLong())
        number(commit.pageIndex.toLong())
        field(commit.pageToken)
        field(commit.nextPageToken)
        number(commit.tokenVersion.toLong())
        number(commit.pageSize.toLong())
        number(commit.observations.size.toLong())
        commit.observations.sortedWith(compareBy<IndexObservation> { it.rowIndex }.thenBy { it.observationId }).forEach { observation ->
            field(observation.observationId)
            number(observation.rowIndex.toLong())
            number(observation.observedAtEpochMillis)
            identity(observation.identity)
            field(observation.location.providerId)
            field(observation.location.sourceId)
            field(observation.location.volumeId)
            field(observation.location.locator.kind.name)
            field(observation.location.locator.providerDocumentId)
            field(observation.location.locator.opaqueValue)
            number(observation.location.observedAtEpochMillis)
            directory(observation.parentDirectory)
            field(observation.metadata.displayName)
            field(observation.metadata.mimeType)
            number(observation.metadata.sizeBytes)
            number(observation.metadata.lastModifiedEpochMillis)
            number(observation.metadata.createdEpochMillis)
            number(if (observation.metadata.isDirectory) 1L else 0L)
            field(observation.metadata.capabilities.read.name)
            field(observation.metadata.capabilities.write.name)
            field(observation.metadata.capabilities.rename.name)
            field(observation.metadata.capabilities.delete.name)
            number(observation.metadata.unknownMetadataFields.size.toLong())
            observation.metadata.unknownMetadataFields.map { it.name }.sorted().forEach(::field)
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonical.toString().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun validateTerminalChainDb(
        db: SQLiteDatabase,
        session: IndexSession,
        work: WorkRow,
        terminalPageIndex: Int,
        expectedSessionFence: Long,
    ): Boolean {
        if (terminalPageIndex < 0) return false
        val rows = db.rawQuery(
            "SELECT c.page_index, c.page_token, c.next_page_token, c.token_version, c.page_size, " +
                "c.attempt_id, a.state, CASE WHEN a.attempt_id IS NOT NULL " +
                "AND a.session_id = c.session_id AND a.generation = c.generation " +
                "AND a.work_id = c.work_id AND a.directory_key = c.directory_key " +
                "AND a.enumeration_id = c.enumeration_id AND a.page_index = c.page_index " +
                "AND a.input_token IS c.input_token AND c.input_token IS c.page_token " +
                "AND a.input_token_version = c.token_version " +
                "AND a.page_size = c.page_size AND a.payload_hash = c.payload_hash " +
                "AND a.canonical_serialization_version = c.canonical_serialization_version " +
                "AND a.session_fencing_token = c.session_fencing_token " +
                "AND a.claim_fencing_token = c.claim_fencing_token " +
                "AND a.access_revision = c.access_revision " +
                "AND a.directory_identity_kind = c.directory_identity_kind " +
                "AND a.provider_directory_id IS c.provider_directory_id " +
                "AND a.volume_id IS c.volume_id " +
                "AND a.directory_schema_version = c.directory_schema_version " +
                "AND c.canonical_serialization_version = 2 " +
                "AND a.canonical_serialization_version = 2 " +
                "AND c.session_fencing_token > 0 AND c.claim_fencing_token > 0 " +
                "AND c.access_revision > 0 AND c.access_revision = w.access_revision " +
                "AND c.directory_identity_kind = w.directory_identity_kind " +
                "AND c.provider_directory_id IS w.provider_directory_id " +
                "AND c.volume_id IS w.volume_id " +
                "AND c.directory_schema_version = w.directory_schema_version " +
                "AND c.directory_key = w.directory_key " +
                "AND w.scope_proven = 1 AND EXISTS (" +
                "SELECT 1 FROM index_session_roots r WHERE r.session_id = w.session_id " +
                "AND r.generation = w.generation AND r.root_directory_key = w.root_directory_key " +
                "AND r.root_directory_key = w.directory_key " +
                "AND r.root_identity_kind = w.directory_identity_kind " +
                "AND r.provider_directory_id IS w.provider_directory_id " +
                "AND r.volume_id IS w.volume_id " +
                "AND r.directory_schema_version = w.directory_schema_version) THEN 1 ELSE 0 END, " +
                "c.session_fencing_token " +
                "FROM index_page_commits c " +
                "JOIN index_directory_work w ON w.work_id = c.work_id " +
                "AND w.session_id = c.session_id AND w.generation = c.generation " +
                "LEFT JOIN index_page_attempts a ON a.attempt_id = c.attempt_id " +
                "WHERE c.session_id = ? AND c.generation = ? AND c.work_id = ? " +
                "AND c.enumeration_id = ? ORDER BY c.page_index",
            arrayOf(
                session.sessionId,
                session.generation.toString(),
                work.workId,
                work.enumerationId,
            ),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        TerminalChainRow(
                            pageIndex = cursor.getInt(0),
                            pageToken = if (cursor.isNull(1)) null else cursor.getString(1),
                            nextPageToken = if (cursor.isNull(2)) null else cursor.getString(2),
                            tokenVersion = cursor.getInt(3),
                            pageSize = cursor.getInt(4),
                            attemptId = if (cursor.isNull(5)) null else cursor.getString(5),
                            attemptState = if (cursor.isNull(6)) null else cursor.getString(6),
                            bindingValid = cursor.getInt(7) == 1,
                            sessionFencingToken = cursor.getLong(8),
                        ),
                    )
                }
            }
        }
        if (rows.isEmpty() || rows.last().pageIndex != terminalPageIndex ||
            rows.last().nextPageToken != null
        ) return false
        rows.forEachIndexed { index, row ->
            if (row.pageIndex != index || row.attemptId == null || row.attemptState != "COMMITTED" ||
                !row.bindingValid || row.tokenVersion <= 0 || row.pageSize <= 0 ||
                row.sessionFencingToken != expectedSessionFence ||
                (index == 0 && row.pageToken != null) ||
                (index > 0 && (row.pageToken == null || rows[index - 1].nextPageToken == null ||
                    rows[index - 1].nextPageToken != row.pageToken))
            ) return false
            if (index > 0 && (row.tokenVersion != rows[0].tokenVersion || row.pageSize != rows[0].pageSize)) {
                return false
            }
        }
        return true
    }

    private fun strictReconciliationEligibleDb(
        db: SQLiteDatabase,
        session: IndexSession,
        access: AccessContext,
        expectedSessionFence: Long,
    ): Boolean {
        val authoritativeScope = countRawDb(
            db,
            "SELECT COUNT(*) FROM index_sessions s " +
                "JOIN index_session_roots r ON r.session_id = s.session_id AND r.generation = s.generation " +
                "WHERE s.session_id = ? AND s.generation = ? AND s.scope_initialization = 'ROOT_COMMITTED' " +
                "AND r.authoritative_root_directory_key = r.root_directory_key " +
                "AND r.authoritative_root_identity_kind = r.root_identity_kind " +
                "AND r.authoritative_provider_directory_id IS r.provider_directory_id " +
                "AND r.authoritative_volume_id IS r.volume_id " +
                "AND r.authoritative_access_scope = r.requested_access_scope " +
                "AND s.legacy_requested_root_directory_key = r.root_directory_key " +
                "AND s.legacy_requested_root_identity_kind = r.root_identity_kind " +
                "AND s.legacy_requested_provider_directory_id IS r.provider_directory_id " +
                "AND s.legacy_requested_volume_id IS r.volume_id " +
                "AND s.legacy_requested_access_scope = r.requested_access_scope",
            arrayOf(session.sessionId, session.generation.toString()),
        )
        if (authoritativeScope != 1) return false
        val ambiguousDiscoveries = countRawDb(
            db,
            "SELECT COUNT(*) FROM (SELECT session_id, generation, discovery_ordinal " +
                "FROM index_directory_discoveries GROUP BY session_id, generation, discovery_ordinal " +
                "HAVING COUNT(*) > 1)",
            emptyArray(),
        )
        val ambiguousEvents = countRawDb(
            db,
            "SELECT COUNT(*) FROM (SELECT session_id, generation, discovery_id, event_ordinal " +
                "FROM index_directory_edge_events " +
                "GROUP BY session_id, generation, discovery_id, event_ordinal HAVING COUNT(*) > 1)",
            emptyArray(),
        )
        val duplicateEventKeys = countRawDb(
            db,
            "SELECT COUNT(*) FROM (SELECT discovery_id, event_key FROM index_directory_edge_events " +
                "GROUP BY discovery_id, event_key HAVING COUNT(*) > 1)",
            emptyArray(),
        )
        val mismatchedEvents = countRawDb(
            db,
            "SELECT COUNT(*) FROM index_directory_edge_events e " +
                "LEFT JOIN index_directory_discoveries d ON d.discovery_id = e.discovery_id " +
                "AND d.session_id = e.session_id AND d.generation = e.generation " +
                "WHERE d.discovery_id IS NULL",
            emptyArray(),
        )
        if (ambiguousDiscoveries != 0 || ambiguousEvents != 0 || duplicateEventKeys != 0 ||
            mismatchedEvents != 0
        ) return false
        val works = db.rawQuery(
            "SELECT work_id, directory_key FROM index_directory_work " +
                "WHERE session_id = ? AND generation = ? AND required_traversal = 1",
            arrayOf(session.sessionId, session.generation.toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.getString(0) to cursor.getString(1))
            }
        }
        if (works.isEmpty() || works.none { it.second == access.rootDirectoryKey }) return false
        val requiredStates = countRawDb(
            db,
            "SELECT COUNT(*) FROM index_directory_work w " +
                "JOIN directory_index_states d ON d.provider_id = w.provider_id " +
                "AND d.source_id = w.source_id AND d.directory_key = w.directory_key " +
                "AND d.session_id = w.session_id AND d.generation = w.generation " +
                "WHERE w.session_id = ? AND w.generation = ? AND w.required_traversal = 1 " +
                "AND d.state = 'FULLY_SCANNED' AND d.enumeration_quality = 'COMPLETE_FLOW'",
            arrayOf(session.sessionId, session.generation.toString()),
        )
        if (requiredStates != works.size) return false
        val unexpectedStates = countRawDb(
            db,
            "SELECT COUNT(*) FROM directory_index_states d " +
                "LEFT JOIN index_directory_work w ON w.session_id = d.session_id " +
                "AND w.generation = d.generation AND w.directory_key = d.directory_key " +
                "WHERE d.session_id = ? AND d.generation = ? " +
                "AND (w.work_id IS NULL OR w.required_traversal != 1)",
            arrayOf(session.sessionId, session.generation.toString()),
        )
        if (unexpectedStates != 0) return false
        works.forEach { (workId, _) ->
            val work = findWorkByIdDb(db, workId) ?: return false
            if (!completedWorkEligibleDb(db, session, work, access, expectedSessionFence)) return false
        }
        val activeAttempts = countRawDb(
            db,
            "SELECT COUNT(*) FROM index_page_attempts WHERE session_id = ? AND generation = ? " +
                "AND state NOT IN ('COMMITTED', 'SUPERSEDED')",
            arrayOf(session.sessionId, session.generation.toString()),
        )
        if (activeAttempts != 0) return false
        val unresolvedDiscoveries = db.rawQuery(
            "SELECT d.discovery_id, d.parent_work_id, d.child_work_id, " +
                "d.parent_directory_key, d.child_directory_key, e.disposition, e.coverage_reducing " +
                "FROM index_directory_discoveries d LEFT JOIN index_directory_edge_events e " +
                "ON e.discovery_id = d.discovery_id AND e.session_id = d.session_id " +
                "AND e.generation = d.generation AND e.event_ordinal = (" +
                "SELECT MAX(event_ordinal) FROM index_directory_edge_events latest " +
                "WHERE latest.discovery_id = d.discovery_id " +
                "AND latest.session_id = d.session_id AND latest.generation = d.generation) " +
                "WHERE d.session_id = ? AND d.generation = ?",
            arrayOf(session.sessionId, session.generation.toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        DiscoveryGuardRow(
                            discoveryId = if (cursor.isNull(0)) null else cursor.getString(0),
                            parentWorkId = if (cursor.isNull(1)) null else cursor.getString(1),
                            childWorkId = if (cursor.isNull(2)) null else cursor.getString(2),
                            parentDirectoryKey = if (cursor.isNull(3)) null else cursor.getString(3),
                            childDirectoryKey = if (cursor.isNull(4)) null else cursor.getString(4),
                            disposition = if (cursor.isNull(5)) null else cursor.getString(5),
                            coverageReducing = if (cursor.isNull(6)) 1 else cursor.getInt(6),
                        ),
                    )
                }
            }
        }
        unresolvedDiscoveries.forEach { discovery ->
            if (discovery.discoveryId == null || discovery.parentWorkId == null ||
                discovery.childWorkId == null || discovery.parentDirectoryKey == null ||
                discovery.childDirectoryKey == null || discovery.disposition == null ||
                discovery.coverageReducing != 0 ||
                discovery.disposition !in setOf("RESOLVED", "RETRY_SUCCEEDED")
            ) return false
            val parent = findWorkByIdDb(db, discovery.parentWorkId) ?: return false
            val child = findWorkByIdDb(db, discovery.childWorkId) ?: return false
            if (parent.sessionId != session.sessionId || parent.generation != session.generation ||
                child.sessionId != session.sessionId || child.generation != session.generation ||
                parent.providerId != session.providerId || parent.sourceId != session.sourceId ||
                child.providerId != session.providerId || child.sourceId != session.sourceId ||
                discovery.parentDirectoryKey != parent.directoryKey ||
                discovery.childDirectoryKey != child.directoryKey ||
                !parent.requiredTraversal || !parent.scopeProven || !child.requiredTraversal ||
                !child.scopeProven || parent.rootDirectoryKey != access.rootDirectoryKey ||
                child.rootDirectoryKey != access.rootDirectoryKey ||
                !completedWorkEligibleDb(db, session, child, access, expectedSessionFence)
            ) return false
        }
        val openConflicts = countRawDb(
            db,
            "SELECT COUNT(*) FROM index_identity_conflicts_unresolved_round3 c " +
                "WHERE c.session_id = ? AND c.generation = ? AND (" +
                "(c.provider_id = ? AND c.source_id = ?) OR " +
                "(c.incoming_provider_id = ? AND c.incoming_source_id = ?))",
            arrayOf(
                session.sessionId,
                session.generation.toString(),
                session.providerId,
                session.sourceId,
                session.providerId,
                session.sourceId,
            ),
        )
        return openConflicts == 0
    }

    private fun completedWorkEligibleDb(
        db: SQLiteDatabase,
        session: IndexSession,
        work: WorkRow,
        access: AccessContext,
        expectedSessionFence: Long,
    ): Boolean {
        val terminalPageIndex = work.terminalPageIndex ?: return false
        return work.sessionId == session.sessionId && work.generation == session.generation &&
            work.requiredTraversal && work.executionState == "COMPLETED" &&
            work.directoryKey == access.rootDirectoryKey && work.rootDirectoryKey == access.rootDirectoryKey &&
            work.terminalOutcome == "COMPLETED" &&
            work.terminalEnumerationId == work.enumerationId &&
            terminalPageIndex == work.lastCommittedPageIndex &&
            work.consistencyClass == "SNAPSHOT_GUARANTEED" && work.reconciliationEligible &&
            work.scopeProven && !work.resourceLimitStop && !work.failureFatal &&
            work.accessBlockReason == "NONE" && work.accessRevision == access.revision &&
            validateTerminalChainDb(db, session, work, terminalPageIndex, expectedSessionFence)
    }

    private fun classifyDiscoveryDb(
        db: SQLiteDatabase,
        request: ClassifyDiscoveryRequest,
    ) {
        val discovery = findDiscoveryDb(db, request.discoveryId)
            ?: throw FileIndexException.NotFound("directory discovery")
        val session = activeSessionForWriteDb(
            db,
            discovery.sessionId,
            discovery.generation,
            request.ownership,
        )
        val successful = request.disposition in setOf("RESOLVED", "RETRY_SUCCEEDED")
        val coverageReducing = if (successful) 0 else 1
        val existing = db.rawQuery(
            "SELECT session_id, generation, disposition, coverage_reducing " +
                "FROM index_directory_edge_events WHERE discovery_id = ? AND event_key = ?",
            arrayOf(discovery.discoveryId, request.eventKey),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        DiscoveryEventReplayRow(
                            sessionId = cursor.getString(0),
                            generation = cursor.getLong(1),
                            disposition = cursor.getString(2),
                            coverageReducing = cursor.getInt(3),
                        ),
                    )
                }
            }
        }
        if (existing.size > 1) {
            throw FileIndexException.IdentityConflict("ambiguous discovery event replay")
        }
        if (existing.size == 1) {
            val row = existing.single()
            if (row.sessionId != discovery.sessionId || row.generation != discovery.generation ||
                row.disposition != request.disposition || row.coverageReducing != coverageReducing
            ) {
                throw FileIndexException.IdentityConflict("discovery event replay mismatch")
            }
            return
        }
        if (successful) {
            val access = requireCurrentAccessDb(db, session)
            val childWorkId = discovery.childWorkId
                ?: throw FileIndexException.InvalidState("successful discovery has no child work")
            val child = findWorkByIdDb(db, childWorkId)
                ?: throw FileIndexException.InvalidState("successful discovery child is missing")
            if (!completedWorkEligibleDb(
                db,
                session,
                child,
                access,
                session.ownership?.fencingToken ?: throw FileIndexException.StaleSession(session.sessionId),
            )) {
                throw FileIndexException.InvalidState("successful discovery child is incomplete")
            }
            val parentWorkId = discovery.parentWorkId
                ?: throw FileIndexException.InvalidState("successful discovery has no parent work")
            val parent = findWorkByIdDb(db, parentWorkId)
                ?: throw FileIndexException.InvalidState("successful discovery parent is missing")
            if (parent.sessionId != session.sessionId || parent.generation != session.generation ||
                child.sessionId != session.sessionId || child.generation != session.generation ||
                parent.providerId != session.providerId || parent.sourceId != session.sourceId ||
                child.providerId != session.providerId || child.sourceId != session.sourceId ||
                discovery.parentDirectoryKey != parent.directoryKey ||
                discovery.childDirectoryKey != child.directoryKey ||
                !parent.requiredTraversal || !parent.scopeProven || !child.requiredTraversal ||
                !child.scopeProven || parent.rootDirectoryKey != access.rootDirectoryKey ||
                child.rootDirectoryKey != access.rootDirectoryKey
            ) {
                throw FileIndexException.InvalidState("discovery scope mismatch")
            }
        }
        val ordinal = db.rawQuery(
            "SELECT COALESCE(MAX(event_ordinal), 0) + 1 FROM index_directory_edge_events " +
                "WHERE session_id = ? AND generation = ? AND discovery_id = ?",
            arrayOf(session.sessionId, session.generation.toString(), discovery.discoveryId),
        ).use { cursor ->
            if (!cursor.moveToFirst()) 1L else cursor.getLong(0)
        }
        val values = ContentValues().apply {
            put("event_id", idGenerator())
            put("discovery_id", discovery.discoveryId)
            put("session_id", session.sessionId)
            put("generation", session.generation)
            put("event_key", request.eventKey)
            put("event_ordinal", ordinal)
            put("disposition", request.disposition)
            put("coverage_reducing", coverageReducing)
            put("created_at_epoch_millis", databaseNowMs(db))
        }
        db.insertOrThrow(NexusDatabase.TABLE_INDEX_DIRECTORY_EDGE_EVENTS, null, values)
    }

    private fun recordDirectoryDiscoveryDb(
        db: SQLiteDatabase,
        commit: IndexPageCommit,
        session: IndexSession,
        observation: IndexObservation,
        prepared: PreparedAttempt?,
    ) {
        if (!observation.metadata.isDirectory) return
        val parent = findWorkDb(
            db,
            session.sessionId,
            session.generation,
            commit.directory.directoryKey!!,
        )
        val childDirectory = observation.identity.providerDocumentId?.let { documentId ->
            DirectoryIdentity.providerDirectory(
                providerId = observation.identity.providerId,
                sourceId = observation.identity.sourceId,
                volumeId = observation.identity.volumeId,
                providerDirectoryId = documentId,
            )
        }
        val childKey = childDirectory?.directoryKey
        if (childDirectory != null && childKey != null) insertWorkDb(db, session, childDirectory, databaseNowMs(db))
        val childWork = childKey?.let { findWorkDb(db, session.sessionId, session.generation, it) }
        val ordinal = db.rawQuery(
            "SELECT COALESCE(MAX(discovery_ordinal), 0) + 1 FROM index_directory_discoveries " +
                "WHERE session_id = ? AND generation = ?",
            arrayOf(session.sessionId, session.generation.toString()),
        ).use { cursor -> if (!cursor.moveToFirst()) 1L else cursor.getLong(0) }
        val discoveryId = idGenerator()
        db.insertOrThrow(
            NexusDatabase.TABLE_INDEX_DIRECTORY_DISCOVERIES,
            null,
            ContentValues().apply {
                put("discovery_id", discoveryId)
                put("session_id", session.sessionId)
                put("generation", session.generation)
                putNullableString("parent_work_id", parent?.workId)
                put("parent_directory_key", commit.directory.directoryKey)
                putNullableString("child_directory_key", childKey)
                putNullableString("child_work_id", childWork?.workId)
                put("discovery_ordinal", ordinal)
                put("created_at_epoch_millis", databaseNowMs(db))
            },
        )
        db.insertOrThrow(
            NexusDatabase.TABLE_INDEX_DIRECTORY_EDGE_EVENTS,
            null,
            ContentValues().apply {
                put("event_id", idGenerator())
                put("discovery_id", discoveryId)
                put("session_id", session.sessionId)
                put("generation", session.generation)
                put("event_key", "observed:${observation.observationId}")
                put("event_ordinal", 1)
                put("disposition", if (childKey == null) "SKIPPED_UNRESOLVABLE" else "ENQUEUED")
                put("coverage_reducing", 1)
                put("created_at_epoch_millis", databaseNowMs(db))
            },
        )
    }

    private fun findDiscoveryDb(db: SQLiteDatabase, discoveryId: String): DiscoveryRow? =
        db.query(
            NexusDatabase.TABLE_INDEX_DIRECTORY_DISCOVERIES,
            null,
            "discovery_id = ?",
            arrayOf(discoveryId),
            null,
            null,
            null,
            "1",
        ).use { cursor ->
            if (!cursor.moveToFirst()) {
                null
            } else {
                DiscoveryRow(
                    discoveryId = cursor.getString(cursor.getColumnIndexOrThrow("discovery_id")),
                    sessionId = cursor.getString(cursor.getColumnIndexOrThrow("session_id")),
                    generation = cursor.getLong(cursor.getColumnIndexOrThrow("generation")),
                    parentWorkId = cursor.nullableString("parent_work_id"),
                    childWorkId = cursor.nullableString("child_work_id"),
                    parentDirectoryKey = cursor.nullableString("parent_directory_key"),
                    childDirectoryKey = cursor.nullableString("child_directory_key"),
                )
            }
        }

    private fun findWorkByIdDb(db: SQLiteDatabase, workId: String): WorkRow? {
        val key = db.rawQuery(
            "SELECT directory_key FROM index_directory_work WHERE work_id = ?",
            arrayOf(workId),
        ).use { cursor -> if (!cursor.moveToFirst()) null else cursor.getString(0) } ?: return null
        val session = db.rawQuery(
            "SELECT session_id, generation FROM index_directory_work WHERE work_id = ?",
            arrayOf(workId),
        ).use { cursor ->
            if (!cursor.moveToFirst()) null else cursor.getString(0) to cursor.getLong(1)
        } ?: return null
        return findWorkDb(db, session.first, session.second, key)
    }

    private fun refreshAccessSnapshotDb(
        db: SQLiteDatabase,
        request: RefreshAccessSnapshotRequest,
        allowBootstrap: Boolean = false,
    ): IndexSession {
        val session = findSessionDb(db, request.sessionId)
            ?: throw FileIndexException.NotFound("session")
        if (session.state == IndexSessionState.COMPLETED) {
            throw FileIndexException.InvalidState("completed sessions are terminal")
        }
        requireResumeOwnershipDb(db, session, request.expectedOwnership)
        val databaseNow = databaseNowMs(db)
        val leaseExpires = session.ownership?.leaseExpiresAtEpochMillis
        if (session.state == IndexSessionState.RUNNING &&
            (leaseExpires == null || databaseNow >= leaseExpires)
        ) {
            throw FileIndexException.StaleSession(session.sessionId)
        }
        val root = findRootDb(db, session)
            ?: throw FileIndexException.IncompatibleResume("requested root is missing")
        if (request.coverageRootDirectoryKey != root.rootDirectoryKey ||
            request.coverageRequestedScope.name != root.requestedAccessScope ||
            root.requestedAccessScope != session.accessScope.name
        ) {
            throw FileIndexException.IncompatibleResume("access snapshot scope mismatch")
        }
        val pointer = db.rawQuery(
            "SELECT access_revision FROM index_session_access WHERE session_id = ? AND generation = ?",
            arrayOf(session.sessionId, session.generation.toString()),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }
        if (pointer == null) {
            if (request.expectedAccessRevision != null) {
                throw FileIndexException.StaleSession(session.sessionId)
            }
        } else if (request.expectedAccessRevision == null ||
            pointer != request.expectedAccessRevision
        ) {
            throw FileIndexException.StaleSession(session.sessionId)
        }
        if (pointer != null) {
            val latestRevision = db.rawQuery(
                "SELECT MAX(access_revision) FROM index_session_access_snapshots " +
                    "WHERE session_id = ? AND generation = ?",
                arrayOf(session.sessionId, session.generation.toString()),
            ).use { cursor ->
                if (!cursor.moveToFirst() || cursor.isNull(0)) null else cursor.getLong(0)
            }
            if (latestRevision != pointer) throw FileIndexException.StaleSession(session.sessionId)
        }
        val authorized = request.accessState == StorageSourceAccessState.ACCESSIBLE &&
            request.coverageGranted
        if (pointer == null) {
            if (!allowBootstrap) {
                throw FileIndexException.InvalidState("provider-backed initial access snapshot required")
            }
            val attempts = countRawDb(
                db,
                "SELECT COUNT(*) FROM index_page_attempts WHERE session_id = ? AND generation = ? " +
                    "AND state IN ('CREATED', 'RUNNING', 'RECEIVED', 'PREPARED')",
                arrayOf(session.sessionId, session.generation.toString()),
            )
            if (attempts != 0) throw FileIndexException.InvalidState("initial access refresh has active attempts")
            val revision = 1L
            insertAccessSnapshotDb(db, session, revision, request, databaseNow)
            db.insertOrThrow(
                NexusDatabase.TABLE_INDEX_SESSION_ACCESS,
                null,
                ContentValues().apply {
                    put("session_id", session.sessionId)
                    put("generation", session.generation)
                    put("access_revision", revision)
                },
            )
            return session
        }
        val oldRevision = pointer
        val newRevision = oldRevision + 1
        insertAccessSnapshotDb(db, session, newRevision, request, databaseNow)
        val pointerUpdated = db.update(
            NexusDatabase.TABLE_INDEX_SESSION_ACCESS,
            ContentValues().apply { put("access_revision", newRevision) },
            "session_id = ? AND generation = ? AND access_revision = ?",
            arrayOf(session.sessionId, session.generation.toString(), oldRevision.toString()),
        )
        if (pointerUpdated != 1) throw FileIndexException.StaleSession(session.sessionId)
        val uncommitted = countRawDb(
            db,
            "SELECT COUNT(*) FROM index_page_attempts WHERE session_id = ? AND generation = ? " +
                "AND state IN ('CREATED', 'RUNNING', 'RECEIVED', 'PREPARED')",
            arrayOf(session.sessionId, session.generation.toString()),
        )
        val superseded = db.update(
            NexusDatabase.TABLE_INDEX_PAGE_ATTEMPTS,
            ContentValues().apply { put("state", "SUPERSEDED") },
            "session_id = ? AND generation = ? AND state IN ('CREATED', 'RUNNING', 'RECEIVED', 'PREPARED')",
            arrayOf(session.sessionId, session.generation.toString()),
        )
        if (superseded != uncommitted) {
            throw FileIndexException.PersistenceFailure(SQLiteException("attempt supersession count mismatch"))
        }
        if (session.state == IndexSessionState.COMPLETED && uncommitted != 0) {
            throw FileIndexException.InvalidState("completed session has active attempts")
        }
        val workRows = db.rawQuery(
            "SELECT work_id, claim_fencing_token, execution_state, last_committed_page_index, terminal_outcome " +
                "FROM index_directory_work WHERE session_id = ? AND generation = ? " +
                "AND required_traversal = 1 AND (terminal_outcome IS NULL OR claim_owner_id IS NOT NULL " +
                "OR claim_lease_expires_at_epoch_millis IS NOT NULL OR active_attempt_id IS NOT NULL)",
            arrayOf(session.sessionId, session.generation.toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        WorkInvalidation(
                            cursor.getString(0),
                            cursor.getLong(1),
                            cursor.getString(2),
                            cursor.getInt(3),
                            if (cursor.isNull(4)) null else cursor.getString(4),
                        ),
                    )
                }
            }
        }
        val blockReason = when {
            authorized -> "REAUTHORIZATION_REQUIRED"
            request.accessState == StorageSourceAccessState.PERMISSION_REVOKED -> "PERMISSION_REVOKED"
            request.accessState == StorageSourceAccessState.PERMISSION_DENIED -> "PERMISSION_DENIED"
            request.accessState == StorageSourceAccessState.TEMPORARILY_UNAVAILABLE ->
                "TEMPORARILY_UNAVAILABLE"
            else -> "UNKNOWN"
        }
        workRows.forEach { work ->
            val executionState = if (work.executionState == "RUNNING") {
                if (work.lastCommittedPageIndex >= 0) "PARTIALLY_COMPLETED" else "PENDING"
            } else {
                work.executionState
            }
            val values = ContentValues().apply {
                if (work.terminalOutcome == null) put("execution_state", executionState)
                put("access_block_reason", blockReason)
                put("claim_fencing_token", work.claimFence + 1)
                putNull("claim_owner_id")
                putNull("claim_lease_expires_at_epoch_millis")
                putNull("active_attempt_id")
                put("updated_at_epoch_millis", databaseNow)
            }
            val updated = db.update(
                NexusDatabase.TABLE_INDEX_DIRECTORY_WORK,
                values,
                "work_id = ? AND claim_fencing_token = ? AND terminal_outcome IS ?",
                arrayOf(work.workId, work.claimFence.toString(), work.terminalOutcome),
            )
            if (updated != 1) throw FileIndexException.StaleSession(session.sessionId)
        }
        if (session.state == IndexSessionState.COMPLETED) return session
        if (session.state != IndexSessionState.RUNNING) {
            val updated = session.copy(updatedAtEpochMillis = clock())
            return transitionSessionOwnershipDb(db, session, updated)
        }
        val newState: IndexSessionState
        val failureReason: IndexFailureReason
        when {
            authorized -> {
                newState = IndexSessionState.NEEDS_REVALIDATION
                failureReason = IndexFailureReason.REVALIDATION_REQUIRED
            }
            request.accessState == StorageSourceAccessState.PERMISSION_REVOKED -> {
                newState = IndexSessionState.NEEDS_REVALIDATION
                failureReason = IndexFailureReason.PERMISSION_REVOKED
            }
            request.accessState == StorageSourceAccessState.PERMISSION_DENIED -> {
                newState = IndexSessionState.NEEDS_REVALIDATION
                failureReason = IndexFailureReason.PERMISSION_DENIED
            }
            request.accessState == StorageSourceAccessState.TEMPORARILY_UNAVAILABLE -> {
                newState = IndexSessionState.FAILED
                failureReason = IndexFailureReason.TEMPORARILY_UNAVAILABLE
            }
            else -> {
                newState = IndexSessionState.NEEDS_REVALIDATION
                failureReason = IndexFailureReason.REVALIDATION_REQUIRED
            }
        }
        val updated = session.copy(
            state = newState,
            failureReason = failureReason,
            completedAtEpochMillis = clock(),
            updatedAtEpochMillis = clock(),
        )
        return transitionSessionOwnershipDb(db, session, updated)
    }

    private fun insertAccessSnapshotDb(
        db: SQLiteDatabase,
        session: IndexSession,
        revision: Long,
        request: RefreshAccessSnapshotRequest,
        databaseNow: Long,
    ) {
        val values = ContentValues().apply {
            put("session_id", session.sessionId)
            put("generation", session.generation)
            put("access_revision", revision)
            put("access_state", request.accessState.name)
            put("coverage_granted", if (request.coverageGranted) 1 else 0)
            putNullableString("coverage_root_directory_key", request.coverageRootDirectoryKey)
            put("coverage_requested_scope", request.coverageRequestedScope.name)
            put("created_at_epoch_millis", databaseNow)
        }
        db.insertOrThrow(NexusDatabase.TABLE_INDEX_SESSION_ACCESS_SNAPSHOTS, null, values)
    }

    private fun nextFenceDb(db: SQLiteDatabase, providerId: String, sourceId: String): Long {
        val max = db.rawQuery(
            "SELECT MAX(value) FROM (" +
                "SELECT fencing_token AS value FROM index_sessions " +
                "WHERE provider_id = ? AND source_id = ? AND fencing_token IS NOT NULL " +
                "UNION ALL " +
                "SELECT fencing_token AS value FROM index_source_runtime " +
                "WHERE provider_id = ? AND source_id = ? AND fencing_token IS NOT NULL)",
            arrayOf(providerId, sourceId, providerId, sourceId),
        ).use { cursor ->
            if (!cursor.moveToFirst() || cursor.isNull(0)) 0L else cursor.getLong(0)
        }
        return max + 1
    }

    private fun insertRuntimeCasDb(
        db: SQLiteDatabase,
        providerId: String,
        sourceId: String,
        runtime: RuntimeRow?,
        session: IndexSession,
        databaseNow: Long,
    ) {
        val ownership = session.ownership ?: throw FileIndexException.InvalidState("ownership required")
        val values = ContentValues().apply {
            put("provider_id", providerId)
            put("source_id", sourceId)
            put("generation", session.generation)
            put("active_session_id", session.sessionId)
            put("fencing_token", ownership.fencingToken)
            put("updated_at_epoch_millis", databaseNow)
        }
        if (runtime == null) {
            db.insertOrThrow(NexusDatabase.TABLE_INDEX_SOURCE_RUNTIME, null, values)
            return
        }
        val updated = db.update(
            NexusDatabase.TABLE_INDEX_SOURCE_RUNTIME,
            values,
            "provider_id = ? AND source_id = ? AND generation = ? " +
                "AND active_session_id IS ? AND fencing_token IS ?",
            arrayOf(
                providerId,
                sourceId,
                runtime.generation.toString(),
                runtime.activeSessionId,
                runtime.fencingToken?.toString(),
            ),
        )
        if (updated != 1) throw FileIndexException.StaleSession(session.sessionId)
    }

    private fun updateRuntimeFenceDb(
        db: SQLiteDatabase,
        providerId: String,
        sourceId: String,
        generation: Long,
        activeSessionId: String,
        oldFence: Long?,
        newFence: Long,
        databaseNow: Long,
    ) {
        val values = ContentValues().apply {
            put("fencing_token", newFence)
            put("updated_at_epoch_millis", databaseNow)
        }
        val updated = db.update(
            NexusDatabase.TABLE_INDEX_SOURCE_RUNTIME,
            values,
            "provider_id = ? AND source_id = ? AND generation = ? " +
                "AND active_session_id = ? AND fencing_token IS ?",
            arrayOf(
                providerId,
                sourceId,
                generation.toString(),
                activeSessionId,
                oldFence?.toString(),
            ),
        )
        if (updated != 1) throw FileIndexException.StaleSession(activeSessionId)
    }

    private fun insertRequestedRootDb(
        db: SQLiteDatabase,
        session: IndexSession,
        directory: DirectoryIdentity,
    ) {
        val key = directory.directoryKey
            ?: throw FileIndexException.InvalidDirectoryIdentity("root is not resumable")
        val values = ContentValues().apply {
            put("session_id", session.sessionId)
            put("generation", session.generation)
            put("root_directory_key", key)
            put("root_identity_kind", directory.kind.name)
            putNullableString("provider_directory_id", directory.providerDirectoryId)
            putNullableString("volume_id", directory.volumeId)
            put("requested_access_scope", session.accessScope.name)
            put("authoritative_root_directory_key", key)
            put("authoritative_root_identity_kind", directory.kind.name)
            putNullableString("authoritative_provider_directory_id", directory.providerDirectoryId)
            putNullableString("authoritative_volume_id", directory.volumeId)
            put("authoritative_access_scope", session.accessScope.name)
            put("identity_schema_version", session.schemaVersions.identity)
            put("directory_schema_version", session.schemaVersions.directory)
            put("session_schema_version", session.schemaVersions.session)
        }
        db.insertOrThrow(NexusDatabase.TABLE_INDEX_SESSION_ROOTS, null, values)
    }

    private fun insertWorkDb(
        db: SQLiteDatabase,
        session: IndexSession,
        directory: DirectoryIdentity,
        databaseNow: Long,
    ) {
        val key = directory.directoryKey
            ?: throw FileIndexException.InvalidDirectoryIdentity("directory is not resumable")
        val existing = findWorkDb(db, session.sessionId, session.generation, key)
        if (existing != null) return
        val rootKey = findRootDb(db, session)?.rootDirectoryKey
            ?: throw FileIndexException.IncompatibleResume("requested root is missing")
        val values = ContentValues().apply {
            put("work_id", idGenerator())
            put("session_id", session.sessionId)
            put("generation", session.generation)
            put("provider_id", session.providerId)
            put("source_id", session.sourceId)
            put("directory_key", key)
            put("root_directory_key", rootKey)
            put("directory_identity_kind", directory.kind.name)
            putNullableString("provider_directory_id", directory.providerDirectoryId)
            putNullableString("volume_id", directory.volumeId)
            put("directory_schema_version", directory.schemaVersion)
            put("required_traversal", 1)
            put("execution_state", "PENDING")
            putNull("terminal_outcome")
            put("enumeration_id", idGenerator())
            putNull("terminal_enumeration_id")
            putNull("access_revision")
            put("access_block_reason", "NONE")
            putNull("claim_owner_id")
            putNull("claim_lease_expires_at_epoch_millis")
            put("claim_fencing_token", 1)
            putNull("active_attempt_id")
            put("last_committed_page_index", -1)
            putNull("terminal_page_index")
            put("resume_compatible", 1)
            put("resource_limit_stop", 0)
            put("failure_fatal", 0)
            put("consistency_class", "UNKNOWN")
            put("reconciliation_eligible", 0)
            put("scope_proven", if (key == rootKey) 1 else 0)
            put("created_at_epoch_millis", databaseNow)
            put("updated_at_epoch_millis", databaseNow)
        }
        db.insertOrThrow(NexusDatabase.TABLE_INDEX_DIRECTORY_WORK, null, values)
    }

    private fun findWorkDb(
        db: SQLiteDatabase,
        sessionId: String,
        generation: Long,
        directoryKey: String,
    ): WorkRow? = db.query(
        NexusDatabase.TABLE_INDEX_DIRECTORY_WORK,
        null,
        "session_id = ? AND generation = ? AND directory_key = ?",
        arrayOf(sessionId, generation.toString(), directoryKey),
        null,
        null,
        null,
        "1",
    ).use { cursor ->
        if (!cursor.moveToFirst()) return@use null
        WorkRow(
            workId = cursor.getString(cursor.getColumnIndexOrThrow("work_id")),
            sessionId = cursor.getString(cursor.getColumnIndexOrThrow("session_id")),
            generation = cursor.getLong(cursor.getColumnIndexOrThrow("generation")),
            providerId = cursor.getString(cursor.getColumnIndexOrThrow("provider_id")),
            sourceId = cursor.getString(cursor.getColumnIndexOrThrow("source_id")),
            directoryKey = cursor.getString(cursor.getColumnIndexOrThrow("directory_key")),
            rootDirectoryKey = cursor.nullableString("root_directory_key"),
            directoryIdentityKind = cursor.nullableString("directory_identity_kind")?.let {
                DirectoryIdentityKind.valueOf(it)
            },
            providerDirectoryId = cursor.nullableString("provider_directory_id"),
            volumeId = cursor.nullableString("volume_id"),
            directorySchemaVersion = cursor.nullableString("directory_schema_version")?.toInt(),
            enumerationId = cursor.getString(cursor.getColumnIndexOrThrow("enumeration_id")),
            executionState = cursor.getString(cursor.getColumnIndexOrThrow("execution_state")),
            terminalOutcome = cursor.nullableString("terminal_outcome"),
            terminalEnumerationId = cursor.nullableString("terminal_enumeration_id"),
            accessRevision = cursor.nullableString("access_revision")?.toLong(),
            accessBlockReason = cursor.getString(cursor.getColumnIndexOrThrow("access_block_reason")),
            claimOwnerId = cursor.nullableString("claim_owner_id"),
            claimLease = cursor.nullableString("claim_lease_expires_at_epoch_millis")?.toLong(),
            claimFence = cursor.getLong(cursor.getColumnIndexOrThrow("claim_fencing_token")),
            activeAttemptId = cursor.nullableString("active_attempt_id"),
            lastCommittedPageIndex = cursor.getInt(cursor.getColumnIndexOrThrow("last_committed_page_index")),
            terminalPageIndex = cursor.nullableString("terminal_page_index")?.toInt(),
            resumeCompatible = cursor.getInt(cursor.getColumnIndexOrThrow("resume_compatible")) == 1,
            resourceLimitStop = cursor.getInt(cursor.getColumnIndexOrThrow("resource_limit_stop")) == 1,
            failureFatal = cursor.getInt(cursor.getColumnIndexOrThrow("failure_fatal")) == 1,
            consistencyClass = cursor.getString(cursor.getColumnIndexOrThrow("consistency_class")),
            reconciliationEligible = cursor.getInt(cursor.getColumnIndexOrThrow("reconciliation_eligible")) == 1,
            scopeProven = cursor.getInt(cursor.getColumnIndexOrThrow("scope_proven")) == 1,
            requiredTraversal = cursor.getInt(cursor.getColumnIndexOrThrow("required_traversal")) == 1,
        )
    }

    private fun findRootDb(db: SQLiteDatabase, session: IndexSession): RootRow? = db.query(
        NexusDatabase.TABLE_INDEX_SESSION_ROOTS,
        null,
        "session_id = ? AND generation = ?",
        arrayOf(session.sessionId, session.generation.toString()),
        null,
        null,
        null,
        "1",
    ).use { cursor ->
        if (!cursor.moveToFirst()) {
            null
        } else {
            val authoritativeScope = countRawDb(
                db,
                "SELECT COUNT(*) FROM index_sessions s " +
                    "JOIN index_session_roots r ON r.session_id = s.session_id AND r.generation = s.generation " +
                    "WHERE s.session_id = ? AND s.generation = ? AND s.scope_initialization = 'ROOT_COMMITTED' " +
                    "AND r.authoritative_root_directory_key = r.root_directory_key " +
                    "AND r.authoritative_root_identity_kind = r.root_identity_kind " +
                    "AND r.authoritative_provider_directory_id IS r.provider_directory_id " +
                    "AND r.authoritative_volume_id IS r.volume_id " +
                    "AND r.authoritative_access_scope = r.requested_access_scope " +
                    "AND s.legacy_requested_root_directory_key = r.root_directory_key " +
                    "AND s.legacy_requested_root_identity_kind = r.root_identity_kind " +
                    "AND s.legacy_requested_provider_directory_id IS r.provider_directory_id " +
                    "AND s.legacy_requested_volume_id IS r.volume_id " +
                    "AND s.legacy_requested_access_scope = r.requested_access_scope",
                arrayOf(session.sessionId, session.generation.toString()),
            )
            if (authoritativeScope != 1) return@use null
            val directory = DirectoryIdentity(
                providerId = session.providerId,
                sourceId = session.sourceId,
                volumeId = cursor.nullableString("volume_id"),
                providerDirectoryId = cursor.nullableString("provider_directory_id"),
                kind = DirectoryIdentityKind.valueOf(cursor.getString(cursor.getColumnIndexOrThrow("root_identity_kind"))),
                schemaVersion = cursor.getInt(cursor.getColumnIndexOrThrow("directory_schema_version")),
            )
            val rootKey = cursor.nullableString("root_directory_key")
            if (rootKey != directory.directoryKey ||
                directory.schemaVersion != session.schemaVersions.directory ||
                cursor.getInt(cursor.getColumnIndexOrThrow("identity_schema_version")) != session.schemaVersions.identity ||
                cursor.getInt(cursor.getColumnIndexOrThrow("session_schema_version")) != session.schemaVersions.session
            ) {
                throw FileIndexException.InvalidDirectoryIdentity("requested root identity is invalid")
            }
            RootRow(
                rootDirectoryKey = rootKey,
                requestedAccessScope = cursor.getString(
                    cursor.getColumnIndexOrThrow("requested_access_scope"),
                ),
                directory = directory,
            )
        }
    }

    private fun requireCurrentAccessDb(db: SQLiteDatabase, session: IndexSession): AccessContext {
        val root = findRootDb(db, session)
            ?: throw FileIndexException.IncompatibleResume("requested root is missing")
        val pointer = db.rawQuery(
            "SELECT access_revision FROM index_session_access WHERE session_id = ? AND generation = ?",
            arrayOf(session.sessionId, session.generation.toString()),
        ).use { cursor ->
            if (!cursor.moveToFirst()) null else cursor.getLong(0)
        } ?: throw FileIndexException.IncompatibleResume("access snapshot is missing")
        val latestRevision = db.rawQuery(
            "SELECT MAX(access_revision) FROM index_session_access_snapshots " +
                "WHERE session_id = ? AND generation = ?",
            arrayOf(session.sessionId, session.generation.toString()),
        ).use { cursor ->
            if (!cursor.moveToFirst() || cursor.isNull(0)) null else cursor.getLong(0)
        }
        if (latestRevision != pointer) {
            throw FileIndexException.IncompatibleResume("access pointer is stale")
        }
        val snapshot = db.rawQuery(
            "SELECT access_state, coverage_granted, coverage_root_directory_key, " +
                "coverage_requested_scope FROM index_session_access_snapshots " +
                "WHERE session_id = ? AND generation = ? AND access_revision = ?",
            arrayOf(session.sessionId, session.generation.toString(), pointer.toString()),
        ).use { cursor ->
            if (!cursor.moveToFirst()) {
                null
            } else {
                AccessSnapshotRow(
                    accessState = cursor.getString(0),
                    coverageGranted = cursor.getInt(1) == 1,
                    coverageRootDirectoryKey = if (cursor.isNull(2)) null else cursor.getString(2),
                    coverageRequestedScope = cursor.getString(3),
                )
            }
        } ?: throw FileIndexException.IncompatibleResume("access snapshot is missing")
        if (snapshot.accessState != StorageSourceAccessState.ACCESSIBLE.name ||
            !snapshot.coverageGranted ||
            snapshot.coverageRootDirectoryKey != root.rootDirectoryKey ||
            snapshot.coverageRequestedScope != root.requestedAccessScope ||
            root.requestedAccessScope != session.accessScope.name
        ) {
            throw FileIndexException.IncompatibleResume("access scope is not authorized")
        }
        return AccessContext(pointer, root.rootDirectoryKey, root.requestedAccessScope, root.directory)
    }

    private fun requireResumeOwnershipDb(
        db: SQLiteDatabase,
        session: IndexSession,
        expected: IndexSessionOwnership,
    ) {
        val current = session.ownership ?: throw FileIndexException.StaleSession(session.sessionId)
        if (current.fencingToken != expected.fencingToken ||
            current.ownerId != expected.ownerId ||
            current.leaseExpiresAtEpochMillis != expected.leaseExpiresAtEpochMillis
        ) {
            throw FileIndexException.StaleSession(session.sessionId)
        }
        val runtime = findRuntimeDb(db, session.providerId, session.sourceId)
        if (runtime?.activeSessionId != session.sessionId ||
            runtime.generation != session.generation ||
            runtime.fencingToken != current.fencingToken
        ) {
            throw FileIndexException.StaleSession(session.sessionId)
        }
    }

    private fun validateResumeStateDb(
        db: SQLiteDatabase,
        session: IndexSession,
        resume: IndexResumeState,
    ) {
        if (resume.providerId != session.providerId || resume.sourceId != session.sourceId ||
            resume.sessionId != session.sessionId || resume.generation != session.generation ||
            resume.schemaVersions != session.schemaVersions
        ) {
            throw FileIndexException.IncompatibleResume("resume identity mismatch")
        }
        val key = resume.directory.directoryKey
            ?: throw FileIndexException.IncompatibleResume("resume directory is not resumable")
        val directory = findDirectoryDb(db, session.providerId, session.sourceId, key)
        if (directory == null || directory.sessionId != session.sessionId ||
            directory.generation != session.generation ||
            directory.lastPageIndex + 1 != resume.pageIndex ||
            directory.nextPageToken != resume.pageToken ||
            directory.tokenVersion != resume.tokenVersion
        ) {
            throw FileIndexException.IncompatibleResume("resume state mismatch")
        }
    }

    private fun requireCompatibleWorkDb(db: SQLiteDatabase, session: IndexSession) {
        val incompatible = countRawDb(
            db,
            "SELECT COUNT(*) FROM index_directory_work WHERE session_id = ? AND generation = ? " +
                "AND required_traversal = 1 AND terminal_outcome IS NULL AND resume_compatible != 1",
            arrayOf(session.sessionId, session.generation.toString()),
        )
        if (incompatible != 0) {
            throw FileIndexException.IncompatibleResume("work requires a new enumeration")
        }
        val terminalClaims = countRawDb(
            db,
            "SELECT COUNT(*) FROM index_directory_work WHERE session_id = ? AND generation = ? " +
                "AND terminal_outcome IS NOT NULL AND " +
                "(claim_owner_id IS NOT NULL OR active_attempt_id IS NOT NULL)",
            arrayOf(session.sessionId, session.generation.toString()),
        )
        if (terminalClaims != 0) throw FileIndexException.InvalidState("terminal work has an active claim")
    }

    private fun rebindWorkDb(
        db: SQLiteDatabase,
        session: IndexSession,
        accessRevision: Long,
        databaseNow: Long,
    ) {
        val workIds = db.rawQuery(
            "SELECT work_id, claim_fencing_token FROM index_directory_work " +
                "WHERE session_id = ? AND generation = ? AND required_traversal = 1 " +
                "AND terminal_outcome IS NULL",
            arrayOf(session.sessionId, session.generation.toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        cursor.getString(0) to cursor.getLong(1),
                    )
                }
            }
        }
        workIds.forEach { (workId, claimFence) ->
            val values = ContentValues().apply {
                put("access_revision", accessRevision)
                put("access_block_reason", "NONE")
                put("claim_fencing_token", claimFence + 1)
                putNull("claim_owner_id")
                putNull("claim_lease_expires_at_epoch_millis")
                putNull("active_attempt_id")
                put("updated_at_epoch_millis", databaseNow)
            }
            val updated = db.update(
                NexusDatabase.TABLE_INDEX_DIRECTORY_WORK,
                values,
                "work_id = ? AND claim_fencing_token = ?",
                arrayOf(workId, claimFence.toString()),
            )
            if (updated != 1) {
                throw FileIndexException.PersistenceFailure(SQLiteException("work rebind count mismatch"))
            }
        }
    }

    private fun findReconciliationProofDb(
        db: SQLiteDatabase,
        sessionId: String,
        generation: Long,
    ): ReconciliationProofRow? = db.query(
        NexusDatabase.TABLE_INDEX_RECONCILIATION_RUNS,
        null,
        "session_id = ? AND generation = ?",
        arrayOf(sessionId, generation.toString()),
        null,
        null,
        null,
        "1",
    ).use { cursor ->
        if (!cursor.moveToFirst()) {
            null
        } else {
            ReconciliationProofRow(
                proofId = cursor.getString(cursor.getColumnIndexOrThrow("proof_id")),
                sessionId = cursor.getString(cursor.getColumnIndexOrThrow("session_id")),
                generation = cursor.getLong(cursor.getColumnIndexOrThrow("generation")),
                originalSessionFencingToken = cursor.getLong(
                    cursor.getColumnIndexOrThrow("original_session_fencing_token"),
                ),
                originalOwnerId = cursor.getString(cursor.getColumnIndexOrThrow("original_owner_id")),
                terminalSessionFencingToken = cursor.getLong(
                    cursor.getColumnIndexOrThrow("terminal_session_fencing_token"),
                ),
                terminalRuntimeFencingToken = cursor.getLong(
                    cursor.getColumnIndexOrThrow("terminal_runtime_fencing_token"),
                ),
                accessRevision = cursor.getLong(cursor.getColumnIndexOrThrow("access_revision")),
                rootDirectoryKey = cursor.getString(cursor.getColumnIndexOrThrow("root_directory_key")),
                requestedScope = cursor.getString(cursor.getColumnIndexOrThrow("requested_scope")),
                result = cursor.getString(cursor.getColumnIndexOrThrow("result")),
                evidenceState = cursor.getString(cursor.getColumnIndexOrThrow("evidence_state")),
            )
        }
    }

    private fun insertReconciliationProofDb(
        db: SQLiteDatabase,
        session: IndexSession,
        access: AccessContext,
        terminalFence: Long,
        proofId: String,
    ) {
        val ownership = session.ownership ?: throw FileIndexException.StaleSession(session.sessionId)
        val owner = ownership.ownerId ?: throw FileIndexException.StaleSession(session.sessionId)
        db.insertOrThrow(
            NexusDatabase.TABLE_INDEX_RECONCILIATION_RUNS,
            null,
            ContentValues().apply {
                put("proof_id", proofId)
                put("session_id", session.sessionId)
                put("generation", session.generation)
                put("proof_version", 1)
                put("original_session_fencing_token", ownership.fencingToken)
                put("original_owner_id", owner)
                put("terminal_session_fencing_token", terminalFence)
                put("terminal_runtime_fencing_token", terminalFence)
                put("access_revision", access.revision)
                put("root_directory_key", access.rootDirectoryKey)
                put("requested_scope", access.requestedScope)
                put("result", "COMPLETED")
                put("evidence_state", NexusDatabaseSchema6.EVIDENCE_VERIFIED)
                put("created_at_epoch_millis", databaseNowMs(db))
            },
        )
    }

    private fun validateReconciliationReplayOwnershipDb(
        db: SQLiteDatabase,
        session: IndexSession,
        proof: ReconciliationProofRow,
        supplied: IndexWriteOwnership?,
    ) {
        val ownership = supplied ?: throw FileIndexException.InvalidState("schema-4 ownership required")
        val current = session.ownership ?: throw FileIndexException.StaleSession(session.sessionId)
        if (session.state != IndexSessionState.COMPLETED ||
            current.fencingToken != proof.terminalSessionFencingToken ||
            current.ownerId != null || current.leaseExpiresAtEpochMillis != null ||
            ownership.sessionFencingToken != proof.originalSessionFencingToken ||
            ownership.ownerId != proof.originalOwnerId ||
            ownership.claimFencingToken != null || ownership.attemptId != null ||
            (ownership.accessRevision != null && ownership.accessRevision != proof.accessRevision)
        ) {
            throw FileIndexException.StaleSession(session.sessionId)
        }
        val runtime = findRuntimeDb(db, session.providerId, session.sourceId)
        if (runtime?.activeSessionId != session.sessionId || runtime.generation != session.generation ||
            runtime.fencingToken != proof.terminalRuntimeFencingToken
        ) {
            throw FileIndexException.StaleSession(session.sessionId)
        }
    }

    private fun transitionSessionOwnershipDb(
        db: SQLiteDatabase,
        oldSession: IndexSession,
        updated: IndexSession,
        reconciliationResult: String? = null,
        reconciliationProofId: String? = null,
        newFenceOverride: Long? = null,
    ): IndexSession {
        val databaseNow = databaseNowMs(db)
        val newFence = newFenceOverride ?: nextFenceDb(db, oldSession.providerId, oldSession.sourceId)
        val transitioned = updated.copy(
            ownership = IndexSessionOwnership(
                fencingToken = newFence,
                ownerId = null,
                leaseExpiresAtEpochMillis = null,
            ),
        )
        val values = c.sessionValues(transitioned).apply {
            putAll(c.ownershipValues(transitioned))
            if (reconciliationResult != null) put("reconciliation_result", reconciliationResult)
            if (reconciliationProofId != null) {
                put("reconciliation_proof_id", reconciliationProofId)
            } else if (reconciliationResult != null) {
                putNull("reconciliation_proof_id")
            }
        }
        val count = db.update(
            NexusDatabase.TABLE_INDEX_SESSIONS,
            values,
            "session_id = ? AND generation = ? AND state = ? AND fencing_token = ?",
            arrayOf(
                oldSession.sessionId,
                oldSession.generation.toString(),
                oldSession.state.name,
                oldSession.ownership?.fencingToken.toString(),
            ),
        )
        if (count != 1) throw FileIndexException.StaleSession(oldSession.sessionId)
        updateRuntimeFenceDb(
            db,
            oldSession.providerId,
            oldSession.sourceId,
            oldSession.generation,
            oldSession.sessionId,
            oldSession.ownership?.fencingToken,
            newFence,
            databaseNow,
        )
        return transitioned
    }

    private suspend fun <T> withErrors(block: suspend () -> T): T {
        try {
            return block()
        } catch (error: FileIndexException) {
            throw error
        } catch (error: CancellationException) {
            throw error
        } catch (error: SQLiteException) {
            throw FileIndexException.PersistenceFailure(error)
        } catch (error: IllegalArgumentException) {
            throw FileIndexException.InvalidState("invalid persisted index data")
        }
    }

    private data class RootRow(
        val rootDirectoryKey: String?,
        val requestedAccessScope: String,
        val directory: DirectoryIdentity,
    )

    private data class AccessSnapshotRow(
        val accessState: String,
        val coverageGranted: Boolean,
        val coverageRootDirectoryKey: String?,
        val coverageRequestedScope: String,
        val createdAtEpochMillis: Long? = null,
    )

    private data class AccessContext(
        val revision: Long,
        val rootDirectoryKey: String?,
        val requestedScope: String,
        val rootDirectory: DirectoryIdentity,
    )

    private data class WorkRow(
        val workId: String,
        val sessionId: String,
        val generation: Long,
        val providerId: String,
        val sourceId: String,
        val directoryKey: String,
        val rootDirectoryKey: String?,
        val directoryIdentityKind: DirectoryIdentityKind?,
        val providerDirectoryId: String?,
        val volumeId: String?,
        val directorySchemaVersion: Int?,
        val enumerationId: String,
        val executionState: String,
        val terminalOutcome: String?,
        val terminalEnumerationId: String?,
        val accessRevision: Long?,
        val accessBlockReason: String,
        val claimOwnerId: String?,
        val claimLease: Long?,
        val claimFence: Long,
        val activeAttemptId: String?,
        val lastCommittedPageIndex: Int,
        val terminalPageIndex: Int?,
        val resumeCompatible: Boolean,
        val resourceLimitStop: Boolean,
        val failureFatal: Boolean,
        val consistencyClass: String,
        val reconciliationEligible: Boolean,
        val scopeProven: Boolean,
        val requiredTraversal: Boolean,
    )

    private data class TerminalChainRow(
        val pageIndex: Int,
        val pageToken: String?,
        val nextPageToken: String?,
        val tokenVersion: Int,
        val pageSize: Int,
        val attemptId: String?,
        val attemptState: String?,
        val bindingValid: Boolean,
        val sessionFencingToken: Long,
    )

    private data class DiscoveryEventReplayRow(
        val sessionId: String,
        val generation: Long,
        val disposition: String,
        val coverageReducing: Int,
    )

    private data class DiscoveryGuardRow(
        val discoveryId: String?,
        val parentWorkId: String?,
        val childWorkId: String?,
        val parentDirectoryKey: String?,
        val childDirectoryKey: String?,
        val disposition: String?,
        val coverageReducing: Int,
    )

    private data class DiscoveryRow(
        val discoveryId: String,
        val sessionId: String,
        val generation: Long,
        val parentWorkId: String?,
        val childWorkId: String?,
        val parentDirectoryKey: String?,
        val childDirectoryKey: String?,
    )

    private data class ChainRow(
        val pageIndex: Int,
        val pageToken: String?,
        val nextPageToken: String?,
        val tokenVersion: Int,
        val pageSize: Int,
    )

    private data class WorkInvalidation(
        val workId: String,
        val claimFence: Long,
        val executionState: String,
        val lastCommittedPageIndex: Int,
        val terminalOutcome: String?,
    )

    private data class PreparedAttempt(
        val attemptId: String,
        val workId: String,
        val directoryKey: String,
        val enumerationId: String,
        val pageIndex: Int,
        val inputToken: String?,
        val inputTokenVersion: Int,
        val pageSize: Int,
        val payloadHash: String,
        val sessionFencingToken: Long,
        val claimFencingToken: Long,
        val accessRevision: Long,
    )

    private data class ReconciliationProofRow(
        val proofId: String,
        val sessionId: String,
        val generation: Long,
        val originalSessionFencingToken: Long,
        val originalOwnerId: String,
        val terminalSessionFencingToken: Long,
        val terminalRuntimeFencingToken: Long,
        val accessRevision: Long,
        val rootDirectoryKey: String,
        val requestedScope: String,
        val result: String,
        val evidenceState: String,
    )

    private data class RuntimeRow(
        val generation: Long,
        val activeSessionId: String?,
        val fencingToken: Long?,
        val updatedAtEpochMillis: Long,
    )

    private data class PageCommitRow(
        val commitId: String,
        val sessionId: String,
        val generation: Long,
        val directoryKey: String,
        val pageIndex: Int,
        val pageToken: String?,
        val nextPageToken: String?,
        val tokenVersion: Int,
        val attemptId: String?,
        val workId: String?,
        val enumerationId: String?,
        val directoryIdentityKind: DirectoryIdentityKind?,
        val providerDirectoryId: String?,
        val volumeId: String?,
        val directorySchemaVersion: Int?,
        val inputToken: String?,
        val inputTokenVersion: Int?,
        val pageSize: Int?,
        val payloadHash: String?,
        val canonicalSerializationVersion: Int?,
        val sessionFencingToken: Long?,
        val claimFencingToken: Long?,
        val accessRevision: Long?,
    )

    private data class ObservationRow(
        val observationId: String,
        val sessionId: String,
        val generation: Long,
        val directoryKey: String,
        val pageIndex: Int,
        val rowIndex: Int,
        val recordId: String?,
        val providerIdentityKey: String?,
        val locatorKind: String?,
        val locatorProviderDocumentId: String?,
        val locatorOpaqueValue: String?,
        val volumeId: String?,
        val observedAt: Long,
    ) {
        fun matches(
            commit: IndexPageCommit,
            observation: IndexObservation,
            existingFile: IndexedFile? = null,
            checkFile: Boolean = false,
        ): Boolean =
            sessionId == commit.sessionId && generation == commit.generation &&
                directoryKey == commit.directory.directoryKey && pageIndex == commit.pageIndex &&
                rowIndex == observation.rowIndex &&
                providerIdentityKey == observation.identity.providerIdentityKey &&
                locatorKind == observation.location.locator.kind.name &&
                locatorProviderDocumentId == observation.location.locator.providerDocumentId &&
                locatorOpaqueValue == observation.location.locator.opaqueValue &&
                volumeId == observation.location.volumeId && observedAt == observation.observedAtEpochMillis &&
                (!checkFile || (existingFile?.metadata == observation.metadata &&
                    existingFile.parentDirectory?.directoryKey == observation.parentDirectory.directoryKey))
    }

    private data class ObservationOutcome(
        val inserted: Int,
        val updated: Int,
        val conflicts: Int,
    )
}

private fun ContentValues.putNullableString(column: String, value: String?) {
    if (value == null) putNull(column) else put(column, value)
}

private fun android.database.Cursor.nullableString(column: String): String? {
    val index = getColumnIndexOrThrow(column)
    return if (isNull(index)) null else getString(index)
}
