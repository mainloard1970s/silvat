package com.nexus.data.database

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import com.nexus.core.models.CoverageAccessScope
import com.nexus.core.models.DirectoryEnumerationQuality
import com.nexus.core.models.DirectoryIdentity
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
import com.nexus.core.models.IndexSessionState
import com.nexus.core.models.StorageSourceAccessState
import com.nexus.core.models.UnvisitedAreaState
import com.nexus.core.storageapi.CancelIndexSessionRequest
import com.nexus.core.storageapi.CompleteIndexSessionRequest
import com.nexus.core.storageapi.DirectoryCompletion
import com.nexus.core.storageapi.FileIndexException
import com.nexus.core.storageapi.FileIndexRepository
import com.nexus.core.storageapi.FailIndexSessionRequest
import com.nexus.core.storageapi.IndexPageCommit
import com.nexus.core.storageapi.IndexPageCommitResult
import com.nexus.core.storageapi.IndexSessionCompletionResult
import com.nexus.core.storageapi.RegisterDirectoryRequest
import com.nexus.core.storageapi.ResumeIndexSessionRequest
import com.nexus.core.storageapi.StartIndexSessionRequest
import kotlinx.coroutines.CancellationException
import java.util.UUID

class SqliteFileIndexStore(
    private val database: NexusDatabase,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
) : FileIndexRepository {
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
        database.write { db -> completeSession(db, completion) }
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

    private fun startSession(db: SQLiteDatabase, request: StartIndexSessionRequest): IndexSession {
        val runtime = findRuntimeDb(db, request.providerId, request.sourceId)
        val active = runtime?.activeSessionId?.let { findSessionDb(db, it) }
        if (active?.state == IndexSessionState.RUNNING || findActiveSessionDb(
                db,
                request.providerId,
                request.sourceId,
            ) != null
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
        )
        db.insertOrThrow(NexusDatabase.TABLE_INDEX_SESSIONS, null, c.sessionValues(session))
        upsertRuntimeDb(db, request.providerId, request.sourceId, generation, session.sessionId, now)
        request.rootDirectory?.let { directory ->
            val state = DirectoryIndexState(
                directory = directory,
                sessionId = session.sessionId,
                generation = generation,
                state = DirectoryScanState.NOT_SCANNED,
                enumerationQuality = DirectoryEnumerationQuality.UNKNOWN,
                updatedAtEpochMillis = now,
                schemaVersions = request.schemaVersions,
            )
            upsertDirectoryDb(db, state)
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
        val runtime = findRuntimeDb(db, session.providerId, session.sourceId)
        if (runtime?.activeSessionId != session.sessionId || runtime.generation != session.generation) {
            throw FileIndexException.StaleSession(session.sessionId)
        }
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
        val updated = session.copy(
            state = IndexSessionState.RUNNING,
            completedAtEpochMillis = null,
            updatedAtEpochMillis = clock(),
            cancelRequested = false,
            failureReason = null,
        )
        upsertSessionDb(db, updated)
        upsertRuntimeDb(
            db,
            session.providerId,
            session.sourceId,
            session.generation,
            session.sessionId,
            updated.updatedAtEpochMillis,
        )
        return updated
    }

    private fun registerDirectory(
        db: SQLiteDatabase,
        request: RegisterDirectoryRequest,
    ): DirectoryIndexState {
        val session = activeSessionForWriteDb(db, request.sessionId, request.generation)
        requireDirectoryScope(request.directory, session)
        if (request.directory.schemaVersion != session.schemaVersions.directory) {
            throw FileIndexException.InvalidDirectoryIdentity("schema version mismatch")
        }
        val key = request.directory.directoryKey
            ?: throw FileIndexException.InvalidDirectoryIdentity("directory is not resumable")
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
        val existingCommit = findPageCommitDb(db, commit.commitId)
        if (existingCommit != null) {
            if (!pageCommitMatchesDb(db, commit, existingCommit)) {
                throw FileIndexException.IdentityConflict("page commit reuse")
            }
            return pageCommitResultDb(db, commit)
        }
        val session = activeSessionForWriteDb(db, commit.sessionId, commit.generation)
        if (commit.schemaVersions != session.schemaVersions) {
            throw FileIndexException.IncompatibleResume("schema version mismatch")
        }
        requireDirectoryScope(commit.directory, session)
        val directoryKey = commit.directory.directoryKey
            ?: throw FileIndexException.InvalidDirectoryIdentity("directory is not resumable")
        val existingDirectory = findDirectoryDb(
            db,
            session.providerId,
            session.sourceId,
            directoryKey,
        )
        validatePagePosition(commit, session, existingDirectory)
        val now = clock()
        val outcome = applyObservationsDb(db, commit, session)
        db.insertOrThrow(
            NexusDatabase.TABLE_INDEX_PAGE_COMMITS,
            null,
            c.pageCommitValues(
                commitId = commit.commitId,
                sessionId = commit.sessionId,
                generation = commit.generation,
                directoryKey = directoryKey,
                pageIndex = commit.pageIndex,
                pageToken = commit.pageToken,
                nextPageToken = commit.nextPageToken,
                tokenVersion = commit.tokenVersion,
                committedAt = now,
            ),
        )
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
        )
    }

    private fun completeDirectory(
        db: SQLiteDatabase,
        completion: DirectoryCompletion,
    ): DirectoryIndexState {
        val session = activeSessionForWriteDb(db, completion.sessionId, completion.generation)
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
        if (state.state == DirectoryScanState.FULLY_SCANNED &&
            completion.enumerationQuality == DirectoryEnumerationQuality.COMPLETE_FLOW &&
            !completion.mutationObserved
        ) {
            return state
        }
        val now = clock()
        val complete = completion.enumerationQuality == DirectoryEnumerationQuality.COMPLETE_FLOW &&
            !completion.mutationObserved && state.nextPageToken == null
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

    private fun completeSession(
        db: SQLiteDatabase,
        completion: CompleteIndexSessionRequest,
    ): IndexSessionCompletionResult {
        val existing = findSessionDb(db, completion.sessionId)
        if (existing?.state == IndexSessionState.COMPLETED && existing.generation == completion.generation) {
            return IndexSessionCompletionResult(existing, true, existing.progress.itemsStale)
        }
        val session = activeSessionForWriteDb(db, completion.sessionId, completion.generation)
        val states = directoryStatesForSessionDb(db, session)
        val allComplete = states.all {
            it.state == DirectoryScanState.FULLY_SCANNED &&
                it.enumerationQuality == DirectoryEnumerationQuality.COMPLETE_FLOW
        }
        val now = clock()
        if (!allComplete) {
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
            upsertSessionDb(db, updated)
            return IndexSessionCompletionResult(updated, false, 0)
        }
        val staleCandidates = reconcileCompletedDirectoriesDb(db, session, states, now)
        val updated = session.copy(
            state = IndexSessionState.COMPLETED,
            completedAtEpochMillis = now,
            updatedAtEpochMillis = now,
            currentDirectoryKey = null,
            resumeState = null,
            progress = session.progress.copy(itemsStale = session.progress.itemsStale + staleCandidates),
            failureReason = null,
        )
        upsertSessionDb(db, updated)
        return IndexSessionCompletionResult(updated, true, staleCandidates)
    }

    private fun cancelSession(
        db: SQLiteDatabase,
        request: CancelIndexSessionRequest,
    ): IndexSession {
        val session = activeSessionForWriteDb(db, request.sessionId, request.generation)
        val now = clock()
        val updated = session.copy(
            state = IndexSessionState.CANCELLED,
            completedAtEpochMillis = now,
            updatedAtEpochMillis = now,
            cancelRequested = true,
            failureReason = IndexFailureReason.CANCELLED,
        )
        markCurrentDirectoryInterruptedDb(db, session, IndexFailureReason.CANCELLED, now)
        upsertSessionDb(db, updated)
        return updated
    }

    private fun failSession(db: SQLiteDatabase, request: FailIndexSessionRequest): IndexSession {
        val session = activeSessionForWriteDb(db, request.sessionId, request.generation)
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
        upsertSessionDb(db, updated)
        return updated
    }

    private fun applyObservationsDb(
        db: SQLiteDatabase,
        commit: IndexPageCommit,
        session: IndexSession,
    ): ObservationOutcome {
        var inserted = 0
        var updated = 0
        var conflicts = 0
        commit.observations.forEach { observation ->
            val existingObservation = findObservationDb(db, observation.observationId)
            if (existingObservation != null) {
                val existingObservationFile = existingObservation.recordId?.let { findFileDb(db, it) }
                if (!existingObservation.matches(commit, observation, existingObservationFile)) {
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
                    insertObservationDb(db, commit, observation, existingFile.recordId, "CONFLICT")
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
                )
                upsertFileDb(db, updatedFile)
                insertObservationDb(
                    db,
                    commit,
                    observation,
                    existingFile.recordId,
                    if (sameParent && sameLocation) "MATCHED" else "MOVED",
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
            insertObservationDb(db, commit, observation, file.recordId, "NEW")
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
    ): Int {
        if (states.isEmpty()) return 0
        val keys = states.map { it.directory.directoryKey!! }
        val placeholders = keys.joinToString(",") { "?" }
        val selection = buildString {
            append("provider_id = ? AND source_id = ? AND parent_directory_key IN (")
            append(placeholders)
            append(") AND (last_session_id IS NULL OR last_session_id != ?) ")
            append("AND reconciliation_generation < ? ")
            append("AND lifecycle_state NOT IN ('STALE_CANDIDATE', 'CONFLICT', 'SOURCE_REMOVED', 'DELETED_CONFIRMED')")
        }
        val args = mutableListOf<String?>()
        args += session.providerId
        args += session.sourceId
        args += keys
        args += session.sessionId
        args += session.generation.toString()
        val count = countRawDb(db, "SELECT COUNT(*) FROM indexed_files WHERE $selection", args.toTypedArray())
        if (count > 0) {
            val updateArgs = mutableListOf<String?>()
            updateArgs += session.sessionId
            updateArgs += session.generation.toString()
            updateArgs += args
            db.execSQL(
                "UPDATE indexed_files SET lifecycle_state = 'STALE_CANDIDATE', " +
                    "reconciliation_session_id = ?, reconciliation_generation = ? WHERE $selection",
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
        val latestSession = latestSessionDb(db, providerId, sourceId)
        val scope = latestSession?.accessScope ?: CoverageAccessScope.UNKNOWN
        val discovered = countDb(
            db,
            NexusDatabase.TABLE_DIRECTORY_INDEX_STATES,
            "provider_id = ? AND source_id = ?",
            arrayOf(providerId, sourceId),
        )
        val enumerated = countDb(
            db,
            NexusDatabase.TABLE_DIRECTORY_INDEX_STATES,
            "provider_id = ? AND source_id = ? AND state = 'FULLY_SCANNED'",
            arrayOf(providerId, sourceId),
        )
        val inaccessible = countDb(
            db,
            NexusDatabase.TABLE_DIRECTORY_INDEX_STATES,
            "provider_id = ? AND source_id = ? AND state IN " +
                "('TEMPORARILY_INACCESSIBLE', 'PERMISSION_REVOKED', 'FAILED', 'NEEDS_REVALIDATION')",
            arrayOf(providerId, sourceId),
        )
        val temporarilyUnavailableDirectories = countDb(
            db,
            NexusDatabase.TABLE_DIRECTORY_INDEX_STATES,
            "provider_id = ? AND source_id = ? AND state = 'TEMPORARILY_INACCESSIBLE'",
            arrayOf(providerId, sourceId),
        )
        val unvisited = countDb(
            db,
            NexusDatabase.TABLE_DIRECTORY_INDEX_STATES,
            "provider_id = ? AND source_id = ? AND state = 'NOT_SCANNED'",
            arrayOf(providerId, sourceId),
        )
        val observed = countRawDb(
            db,
            "SELECT COUNT(*) FROM index_observations o " +
                "JOIN index_sessions s ON o.session_id = s.session_id " +
                "WHERE s.provider_id = ? AND s.source_id = ?",
            arrayOf(providerId, sourceId),
        )
        val files = countDb(
            db,
            NexusDatabase.TABLE_INDEXED_FILES,
            "provider_id = ? AND source_id = ?",
            arrayOf(providerId, sourceId),
        )
        val incomplete = countDb(
            db,
            NexusDatabase.TABLE_INDEXED_FILES,
            "provider_id = ? AND source_id = ? AND incomplete_metadata = 1",
            arrayOf(providerId, sourceId),
        )
        val partiallyAccessible = scope == CoverageAccessScope.SELECTED ||
            scope == CoverageAccessScope.SINGLE_DOCUMENT ||
            scope == CoverageAccessScope.TREE_SUBTREE
        val temporarilyUnavailable = descriptorState == StorageSourceAccessState.TEMPORARILY_UNAVAILABLE ||
            temporarilyUnavailableDirectories > 0
        val unvisitedState = when {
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
            sourceAccessible = descriptorState == StorageSourceAccessState.ACCESSIBLE,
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
            scopedEnumerationComplete = discovered > 0 && enumerated == discovered &&
                inaccessible == 0 && unvisited == 0,
        )
    }

    private fun activeSessionForWriteDb(
        db: SQLiteDatabase,
        sessionId: String,
        generation: Long,
    ): IndexSession {
        val session = findSessionDb(db, sessionId) ?: throw FileIndexException.StaleSession(sessionId)
        if (session.state != IndexSessionState.RUNNING || session.generation != generation) {
            throw FileIndexException.StaleSession(sessionId)
        }
        val runtime = findRuntimeDb(db, session.providerId, session.sourceId)
        if (runtime?.activeSessionId != sessionId || runtime.generation != generation) {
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
            row.pageToken != commit.pageToken || row.nextPageToken != commit.nextPageToken
        ) {
            return false
        }
        val observationIds = db.query(
            NexusDatabase.TABLE_INDEX_OBSERVATIONS,
            arrayOf(c.OBSERVATION_ID),
            "${c.SESSION_ID} = ? AND ${c.DIRECTORY_KEY} = ? AND ${c.PAGE_INDEX} = ?",
            arrayOf(commit.sessionId, commit.directory.directoryKey, commit.pageIndex.toString()),
            null,
            null,
            "${c.ROW_INDEX} ASC",
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.getString(0))
            }
        }
        if (observationIds != commit.observations.map { it.observationId }) return false
        commit.observations.forEach { observation ->
            val row = findObservationDb(db, observation.observationId) ?: return false
            val file = row.recordId?.let { findFileDb(db, it) }
            if (!row.matches(commit, observation, file)) return false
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
        val inserted = observationCountDb(db, commit, "NEW")
        val updated = observationCountDb(db, commit, "MATCHED") +
            observationCountDb(db, commit, "MOVED")
        val conflicts = observationCountDb(db, commit, "CONFLICT")
        return IndexPageCommitResult(session, directory, inserted, updated, conflicts)
    }

    private fun observationCountDb(
        db: SQLiteDatabase,
        commit: IndexPageCommit,
        disposition: String,
    ): Int = countRawDb(
        db,
        "SELECT COUNT(*) FROM index_observations WHERE session_id = ? AND directory_key = ? " +
            "AND page_index = ? AND disposition = ?",
        arrayOf(
            commit.sessionId,
            commit.directory.directoryKey,
            commit.pageIndex.toString(),
            disposition,
        ),
    )

    private fun insertObservationDb(
        db: SQLiteDatabase,
        commit: IndexPageCommit,
        observation: IndexObservation,
        recordId: String?,
        disposition: String,
    ) {
        db.insertOrThrow(
            NexusDatabase.TABLE_INDEX_OBSERVATIONS,
            null,
            c.observationValues(
                observation = observation,
                sessionId = commit.sessionId,
                generation = commit.generation,
                directoryKey = commit.directory.directoryKey!!,
                pageIndex = commit.pageIndex,
                recordId = recordId,
                disposition = disposition,
            ),
        )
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

    private fun upsertRuntimeDb(
        db: SQLiteDatabase,
        providerId: String,
        sourceId: String,
        generation: Long,
        activeSessionId: String,
        now: Long,
    ) {
        val values = ContentValues().apply {
            put(c.PROVIDER_ID, providerId)
            put(c.SOURCE_ID, sourceId)
            put(c.GENERATION, generation)
            put(c.ACTIVE_SESSION_ID, activeSessionId)
            put(c.UPDATED_AT, now)
        }
        upsertDb(
            db,
            NexusDatabase.TABLE_INDEX_SOURCE_RUNTIME,
            values,
            "${c.PROVIDER_ID} = ? AND ${c.SOURCE_ID} = ?",
            arrayOf(providerId, sourceId),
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

    private data class RuntimeRow(
        val generation: Long,
        val activeSessionId: String?,
    )

    private data class PageCommitRow(
        val commitId: String,
        val sessionId: String,
        val generation: Long,
        val directoryKey: String,
        val pageIndex: Int,
        val pageToken: String?,
        val nextPageToken: String?,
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
            existingFile: IndexedFile?,
        ): Boolean =
            sessionId == commit.sessionId && generation == commit.generation &&
                directoryKey == commit.directory.directoryKey && pageIndex == commit.pageIndex &&
                rowIndex == observation.rowIndex &&
                providerIdentityKey == observation.identity.providerIdentityKey &&
                locatorKind == observation.location.locator.kind.name &&
                locatorProviderDocumentId == observation.location.locator.providerDocumentId &&
                locatorOpaqueValue == observation.location.locator.opaqueValue &&
                volumeId == observation.location.volumeId && observedAt == observation.observedAtEpochMillis &&
                existingFile?.metadata == observation.metadata &&
                existingFile.parentDirectory?.directoryKey == observation.parentDirectory.directoryKey
    }

    private data class ObservationOutcome(
        val inserted: Int,
        val updated: Int,
        val conflicts: Int,
    )
}

private fun android.database.Cursor.nullableString(column: String): String? {
    val index = getColumnIndexOrThrow(column)
    return if (isNull(index)) null else getString(index)
}
