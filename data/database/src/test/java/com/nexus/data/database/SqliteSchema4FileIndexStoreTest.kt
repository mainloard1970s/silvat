package com.nexus.data.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import com.nexus.core.models.CoverageAccessScope
import com.nexus.core.models.DirectoryEnumerationQuality
import com.nexus.core.models.DirectoryIdentity
import com.nexus.core.models.FileCapabilities
import com.nexus.core.models.FileHandle
import com.nexus.core.models.FileIdentity
import com.nexus.core.models.FileLocation
import com.nexus.core.models.FileLocator
import com.nexus.core.models.IndexItemMetadata
import com.nexus.core.models.IndexObservation
import com.nexus.core.models.IndexSession
import com.nexus.core.models.StorageUri
import com.nexus.core.models.StorageSourceAccessState
import com.nexus.core.storageapi.ClaimDirectoryRequest
import com.nexus.core.storageapi.CompleteIndexSessionRequest
import com.nexus.core.storageapi.CreatePageAttemptRequest
import com.nexus.core.storageapi.DirectoryCompletion
import com.nexus.core.storageapi.FileIndexException
import com.nexus.core.storageapi.IndexPageCommit
import com.nexus.core.storageapi.IndexWriteOwnership
import com.nexus.core.storageapi.ClassifyDiscoveryRequest
import com.nexus.core.storageapi.ReceivePageAttemptRequest
import com.nexus.core.storageapi.RefreshAccessSnapshotRequest
import com.nexus.core.storageapi.RegisterDirectoryRequest
import com.nexus.core.storageapi.ResumeIndexSessionRequest
import com.nexus.core.storageapi.StartIndexSessionRequest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SqliteSchema4FileIndexStoreTest {
    private lateinit var context: Context
    private lateinit var database: NexusDatabase
    private lateinit var store: SqliteFileIndexStore
    private var nextId = 0

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(TEST_DATABASE)
        database = NexusDatabase(context, TEST_DATABASE)
        store = newStore()
    }

    @After
    fun tearDown() {
        runBlocking { database.close() }
        context.deleteDatabase(TEST_DATABASE)
    }

    @Test
    fun staleSessionFenceAndRuntimeCasAreRejected() = runBlocking {
        val session = startSession()
        store.commitPage(commit(session, nextPageToken = "next"))
        val cancelled = store.cancelSession(
            com.nexus.core.storageapi.CancelIndexSessionRequest(
                session.sessionId,
                session.generation,
                write(session),
            ),
        )
        val resumed = store.resumeSession(
            ResumeIndexSessionRequest(
                session.sessionId,
                expectedOwnership = cancelled.ownership,
            ),
        )
        assertTrue(resumed.ownership!!.fencingToken > session.ownership!!.fencingToken)
        expectThrows(FileIndexException.StaleSession::class.java) {
            store.commitPage(commit(session, commitId = "stale-session"))
        }
        database.writeImmediate { db ->
            db.execSQL(
                "UPDATE index_source_runtime SET fencing_token = 999999 WHERE provider_id = ? AND source_id = ?",
                arrayOf(PROVIDER, SOURCE),
            )
        }
        expectThrows(FileIndexException.StaleSession::class.java) {
            store.commitPage(commit(resumed, commitId = "stale-runtime"))
        }
    }

    @Test
    fun expiredDatabaseLeaseRejectsPageWrite() = runBlocking {
        val session = startSession()
        database.writeImmediate { db ->
            db.execSQL(
                "UPDATE index_sessions SET lease_expires_at_epoch_millis = 0 WHERE session_id = ?",
                arrayOf(session.sessionId),
            )
        }
        expectThrows(FileIndexException.StaleSession::class.java) {
            store.commitPage(commit(session, commitId = "expired-lease"))
        }
        assertEquals(0, count("index_page_commits"))
    }

    @Test
    fun competingClaimsAndPageCommitsAreSerialized() = runBlocking {
        val session = startSession()
        val claim = store.claimDirectory(claimRequest(session))
        val attempt = createAttempt(session, claim)
        store.receivePageAttempt(
            ReceivePageAttemptRequest(attempt.attemptId, attemptOwnership(session, claim, attempt.attemptId)),
        )
        expectThrows(FileIndexException.InvalidState::class.java) {
            store.claimDirectory(
                claimRequest(session).copy(
                    ownership = write(session).copy(claimFencingToken = claim.claimFencingToken + 1),
                ),
            )
        }
        val ownership = attemptOwnership(session, claim, attempt.attemptId)
        val first = commit(session, commitId = "claim-commit-one", ownership = ownership)
        val second = commit(session, commitId = "claim-commit-two", ownership = ownership)
        store.commitPage(first)
        expectThrows(FileIndexException::class.java) { store.commitPage(second) }
        assertEquals(1, count("index_page_commits"))
    }

    @Test
    fun identicalReplayIsIdempotentAndConflictingReplayFails() = runBlocking {
        val session = startSession()
        val original = commit(session, observations = listOf(observation("one")))
        store.commitPage(original)
        val replay = store.commitPage(original)
        assertEquals(1, replay.inserted)
        assertEquals(1, count("index_page_commits"))
        val conflicting = original.copy(
            observations = listOf(observation("one").copy(metadata = IndexItemMetadata(
                displayName = "changed",
                mimeType = "text/plain",
                sizeBytes = 1,
                lastModifiedEpochMillis = 1,
                createdEpochMillis = 1,
                isDirectory = false,
                capabilities = FileCapabilities(),
            ))),
        )
        expectThrows(FileIndexException.IdentityConflict::class.java) {
            store.commitPage(conflicting)
        }
        assertEquals(1, count("index_page_commits"))
    }

    @Test
    fun brokenPageChainIsRejected() = runBlocking {
        val session = startSession()
        expectThrows(FileIndexException::class.java) {
            store.commitPage(commit(session, pageIndex = 1, pageToken = "missing-parent"))
        }
        assertEquals(0, count("index_page_commits"))
    }

    @Test
    fun accessRevisionChangeSupersedesAttemptAndRejectsStaleCommit() = runBlocking {
        val session = startSession()
        val claim = store.claimDirectory(claimRequest(session))
        val attempt = createAttempt(session, claim)
        store.receivePageAttempt(
            ReceivePageAttemptRequest(attempt.attemptId, attemptOwnership(session, claim, attempt.attemptId)),
        )
        val refreshed = store.refreshAccessSnapshot(refreshRequest(session, expectedAccessRevision = 1L))
        assertEquals(
            com.nexus.core.models.IndexSessionState.NEEDS_REVALIDATION,
            refreshed.state,
        )
        expectThrows(FileIndexException.StaleSession::class.java) {
            store.commitPage(commit(session, ownership = attemptOwnership(session, claim, attempt.attemptId)))
        }
        assertEquals(
            "SUPERSEDED",
            database.read { db ->
                db.rawQuery("SELECT state FROM index_page_attempts WHERE attempt_id = ?", arrayOf(attempt.attemptId))
                    .use { cursor -> cursor.moveToFirst(); cursor.getString(0) }
            },
        )
    }

    @Test
    fun staleInitialAccessRefreshCannotAdvanceCurrentRevision() = runBlocking {
        val session = startSession()
        expectThrows(FileIndexException.StaleSession::class.java) {
            store.refreshAccessSnapshot(refreshRequest(session))
        }
        assertEquals(1, count("index_session_access_snapshots"))
        assertEquals(1, count("index_session_access"))
    }

    @Test
    fun resumeRefreshRaceUsesOnlyCurrentOwnership() = runBlocking {
        val session = startSession()
        store.commitPage(commit(session, nextPageToken = "next"))
        val refreshed = store.refreshAccessSnapshot(refreshRequest(session, expectedAccessRevision = 1L))
        expectThrows(FileIndexException.StaleSession::class.java) {
            store.resumeSession(
                ResumeIndexSessionRequest(session.sessionId, expectedOwnership = session.ownership!!),
            )
        }
        val resumed = store.resumeSession(
            ResumeIndexSessionRequest(
                session.sessionId,
                accessRevalidated = true,
                expectedOwnership = refreshed.ownership!!,
            ),
        )
        assertEquals(session.generation, resumed.generation)
    }

    @Test
    fun accessRefreshCasRejectsStaleConnection() = runBlocking {
        val otherDatabase = NexusDatabase(context, TEST_DATABASE)
        try {
            val otherStore = SqliteFileIndexStore(
                otherDatabase,
                clock = { 1_000L },
                idGenerator = { "other-${++nextId}" },
            )
            val session = startSession()
            store.refreshAccessSnapshot(refreshRequest(session, expectedAccessRevision = 1L))
            expectThrows(FileIndexException.StaleSession::class.java) {
                otherStore.refreshAccessSnapshot(refreshRequest(session, expectedAccessRevision = 1L))
            }
            assertEquals(2, count("index_session_access_snapshots"))
        } finally {
            otherDatabase.close()
        }
    }

    @Test
    fun strictReconciliationCompletesEligibleSnapshotSession() = runBlocking {
        val session = startSession()
        store.commitPage(commit(session, commitId = "snapshot-terminal"))
        store.completeDirectory(
            DirectoryCompletion(
                sessionId = session.sessionId,
                generation = session.generation,
                directory = root,
                pageIndex = 0,
                enumerationQuality = DirectoryEnumerationQuality.COMPLETE_FLOW,
                ownership = write(session),
                consistencyClass = "SNAPSHOT_GUARANTEED",
                reconciliationEligible = true,
            ),
        )
        val result = store.reconcileSession(
            CompleteIndexSessionRequest(session.sessionId, session.generation, write(session)),
        )
        assertTrue(result.reconciled)
        assertEquals(com.nexus.core.models.IndexSessionState.COMPLETED, result.session.state)
        assertEquals(0, staleCount())
    }

    @Test
    fun strictReconciliationRejectsOpenIdentityConflict() = runBlocking {
        val session = startSession()
        store.commitPage(commit(session, commitId = "conflict-terminal"))
        store.completeDirectory(
            DirectoryCompletion(
                sessionId = session.sessionId,
                generation = session.generation,
                directory = root,
                pageIndex = 0,
                enumerationQuality = DirectoryEnumerationQuality.COMPLETE_FLOW,
                ownership = write(session),
                consistencyClass = "SNAPSHOT_GUARANTEED",
                reconciliationEligible = true,
            ),
        )
        database.writeImmediate { db ->
            db.execSQL(
                "INSERT INTO index_identity_conflicts (" +
                    "conflict_id, session_id, generation, provider_id, source_id, reason, state, " +
                    "created_at_epoch_millis) VALUES (?, ?, ?, ?, ?, 'LOCATION_COLLISION', 'OPEN', ?)",
                arrayOf(
                    "open-conflict",
                    session.sessionId,
                    session.generation.toString(),
                    PROVIDER,
                    SOURCE,
                    "1000",
                ),
            )
        }
        val result = store.reconcileSession(
            CompleteIndexSessionRequest(session.sessionId, session.generation, write(session)),
        )
        assertFalse(result.reconciled)
        assertEquals(1, count("index_identity_conflicts"))
    }

    @Test
    fun strictReconciliationRejectsIncompleteTraversal() = runBlocking {
        val session = startSession()
        val child = DirectoryIdentity.providerDirectory(PROVIDER, SOURCE, VOLUME, "child")
        store.registerDirectory(
            RegisterDirectoryRequest(session.sessionId, session.generation, child, write(session)),
        )
        store.commitPage(commit(session))
        store.completeDirectory(
            DirectoryCompletion(
                sessionId = session.sessionId,
                generation = session.generation,
                directory = root,
                pageIndex = 0,
                enumerationQuality = DirectoryEnumerationQuality.COMPLETE_FLOW,
                ownership = write(session),
            ),
        )
        val result = store.reconcileSession(
            CompleteIndexSessionRequest(session.sessionId, session.generation, write(session)),
        )
        assertFalse(result.reconciled)
        assertEquals(0, staleCount())
        assertEquals(2, countWhere("index_directory_work", "required_traversal = 1"))
    }

    @Test
    fun discoveryReplayIsIdempotentAndUnknownDiscoveryBlocksReconciliation() = runBlocking {
        val session = startSession()
        store.commitPage(
            commit(
                session,
                observations = listOf(observation("dir", isDirectory = true)),
                nextPageToken = "next",
            ),
        )
        val discovery = database.read { db ->
            db.rawQuery("SELECT discovery_id FROM index_directory_discoveries", null).use { cursor ->
                cursor.moveToFirst()
                cursor.getString(0)
            }
        }
        assertEquals(1, countWhere("index_directory_work", "scope_proven = 0"))
        val request = ClassifyDiscoveryRequest(
            discoveryId = discovery,
            eventKey = "classify",
            disposition = "DEFERRED",
            ownership = write(session),
        )
        store.classifyDiscovery(request)
        store.classifyDiscovery(request)
        assertEquals(2, count("index_directory_edge_events"))
        expectThrows(FileIndexException.IdentityConflict::class.java) {
            store.classifyDiscovery(request.copy(disposition = "RESOLVED"))
        }
        store.commitPage(
            commit(session, pageIndex = 1, pageToken = "next", commitId = "root-terminal"),
        )
        store.completeDirectory(
            DirectoryCompletion(
                sessionId = session.sessionId,
                generation = session.generation,
                directory = root,
                pageIndex = 1,
                enumerationQuality = DirectoryEnumerationQuality.COMPLETE_FLOW,
                ownership = write(session),
            ),
        )
        val result = store.reconcileSession(
            CompleteIndexSessionRequest(session.sessionId, session.generation, write(session)),
        )
        assertFalse(result.reconciled)
    }

    @Test
    fun accessRefreshOnCancelledSessionAdvancesResumeFence() = runBlocking {
        val session = startSession()
        store.commitPage(commit(session, nextPageToken = "next"))
        val cancelled = store.cancelSession(
            com.nexus.core.storageapi.CancelIndexSessionRequest(
                session.sessionId,
                session.generation,
                write(session),
            ),
        )
        val refreshed = store.refreshAccessSnapshot(
            RefreshAccessSnapshotRequest(
                sessionId = cancelled.sessionId,
                expectedOwnership = cancelled.ownership!!,
                accessState = StorageSourceAccessState.ACCESSIBLE,
                coverageGranted = true,
                coverageRootDirectoryKey = root.directoryKey,
                coverageRequestedScope = cancelled.accessScope,
                expectedAccessRevision = 1L,
            ),
        )
        assertTrue(refreshed.ownership!!.fencingToken > cancelled.ownership!!.fencingToken)
        expectThrows(FileIndexException.StaleSession::class.java) {
            store.resumeSession(
                ResumeIndexSessionRequest(
                    cancelled.sessionId,
                    expectedOwnership = cancelled.ownership!!,
                ),
            )
        }
    }

    @Test
    fun pageCommitRejectsMismatchedAttemptBinding() = runBlocking {
        val session = startSession()
        store.commitPage(commit(session, commitId = "binding-source"))
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db ->
                db.execSQL(
                    "INSERT INTO index_page_commits SELECT " +
                        "'bad-binding', session_id, generation, directory_key, 99, page_token, " +
                        "next_page_token, token_version, committed_at_epoch_millis, attempt_id, " +
                        "'wrong-work', enumeration_id, input_token, input_token_version, page_size, " +
                        "payload_hash, canonical_serialization_version, session_fencing_token, " +
                        "claim_fencing_token, access_revision FROM index_page_commits",
                )
            }
        }
        assertEquals(1, count("index_page_commits"))
    }

    @Test
    fun committedAttemptIdentityCannotBeChanged() = runBlocking {
        val session = startSession()
        val claim = store.claimDirectory(claimRequest(session))
        val attempt = createAttempt(session, claim)
        val ownership = attemptOwnership(session, claim, attempt.attemptId)
        store.receivePageAttempt(ReceivePageAttemptRequest(attempt.attemptId, ownership))
        store.commitPage(commit(session, commitId = "bound-commit", ownership = ownership))
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db ->
                db.execSQL(
                    "UPDATE index_page_attempts SET attempt_id = 'changed-attempt' WHERE attempt_id = ?",
                    arrayOf(attempt.attemptId),
                )
            }
        }
        assertEquals(1, countWhere("index_page_attempts", "attempt_id = '${attempt.attemptId}'"))
    }

    @Test
    fun requiredHistoryCannotBeDeleted() = runBlocking {
        val session = startSession()
        store.commitPage(commit(session))
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db -> db.delete("index_directory_work", null, null) }
        }
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db -> db.delete("index_page_attempts", null, null) }
        }
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db -> db.delete("index_session_access", null, null) }
        }
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db -> db.delete("index_sessions", null, null) }
        }
        assertEquals(1, count("index_directory_work"))
        assertEquals(1, count("index_page_attempts"))
        assertEquals(1, count("index_session_access"))
        assertEquals(1, count("index_sessions"))
    }

    @Test
    fun replaceCannotOverwriteCommittedPage() = runBlocking {
        val session = startSession()
        store.commitPage(commit(session))
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db ->
                db.execSQL("INSERT OR REPLACE INTO index_page_commits SELECT * FROM index_page_commits")
            }
        }
        assertEquals(1, count("index_page_commits"))
    }

    private fun <T : Throwable> expectThrows(type: Class<T>, block: suspend () -> Unit) {
        assertThrows(type) { runBlocking { block() } }
    }

    private fun newStore() = SqliteFileIndexStore(
        database,
        clock = { 1_000L },
        idGenerator = { "id-${++nextId}" },
    )

    private val root = DirectoryIdentity.sourceRoot(PROVIDER, SOURCE, VOLUME)

    private fun startSession(): IndexSession {
        val session = runBlocking {
            store.startSession(
                StartIndexSessionRequest(
                    providerId = PROVIDER,
                    sourceId = SOURCE,
                    rootDirectory = root,
                ),
            )
        }
        return runBlocking { store.refreshAccessSnapshot(refreshRequest(session)) }
    }

    private fun refreshRequest(
        session: IndexSession,
        expectedAccessRevision: Long? = null,
    ) = RefreshAccessSnapshotRequest(
        sessionId = session.sessionId,
        expectedOwnership = session.ownership!!,
        accessState = StorageSourceAccessState.ACCESSIBLE,
        coverageGranted = true,
        coverageRootDirectoryKey = root.directoryKey,
        coverageRequestedScope = session.accessScope,
        expectedAccessRevision = expectedAccessRevision,
    )

    private fun write(session: IndexSession): IndexWriteOwnership {
        val current = session.ownership!!
        return IndexWriteOwnership(
            sessionFencingToken = current.fencingToken,
            ownerId = current.ownerId!!,
        )
    }

    private fun claimRequest(session: IndexSession) = ClaimDirectoryRequest(
        sessionId = session.sessionId,
        generation = session.generation,
        directory = root,
        ownership = write(session),
    )

    private fun attemptOwnership(
        session: IndexSession,
        claim: com.nexus.core.storageapi.DirectoryWorkClaim,
        attemptId: String,
    ) = write(session).copy(
        claimFencingToken = claim.claimFencingToken,
        attemptId = attemptId,
        accessRevision = claim.accessRevision,
    )

    private fun createAttempt(
        session: IndexSession,
        claim: com.nexus.core.storageapi.DirectoryWorkClaim,
    ) = runBlocking {
        store.createPageAttempt(
            CreatePageAttemptRequest(
                sessionId = session.sessionId,
                generation = session.generation,
                workId = claim.workId,
                directory = root,
                enumerationId = claim.enumerationId,
                pageIndex = 0,
                inputToken = null,
                inputTokenVersion = 1,
                pageSize = 100,
                ownership = write(session).copy(
                    claimFencingToken = claim.claimFencingToken,
                    accessRevision = claim.accessRevision,
                ),
            ),
        )
    }

    private fun commit(
        session: IndexSession,
        pageIndex: Int = 0,
        pageToken: String? = null,
        nextPageToken: String? = null,
        commitId: String = "commit-${++nextId}",
        observations: List<IndexObservation> = emptyList(),
        ownership: IndexWriteOwnership = write(session),
    ) = IndexPageCommit(
        commitId = commitId,
        sessionId = session.sessionId,
        generation = session.generation,
        directory = root,
        pageIndex = pageIndex,
        observations = observations,
        pageToken = pageToken,
        nextPageToken = nextPageToken,
        tokenVersion = 1,
        ownership = ownership,
    )

    private fun observation(
        id: String,
        isDirectory: Boolean = false,
    ): IndexObservation {
        val documentId = "document-$id"
        val identity = FileIdentity.providerDocument(PROVIDER, SOURCE, VOLUME, documentId)
        val handle = FileHandle(
            sourceId = SOURCE,
            uri = StorageUri("content://provider/private/$id"),
            providerId = PROVIDER,
            documentId = documentId,
            volumeId = VOLUME,
            isDirectory = isDirectory,
        )
        return IndexObservation(
            observationId = id,
            identity = identity,
            location = FileLocation.fromHandle(handle, 1_000L),
            parentDirectory = root,
            metadata = IndexItemMetadata(
                displayName = "name-$id",
                mimeType = if (isDirectory) "inode/directory" else "text/plain",
                sizeBytes = 1,
                lastModifiedEpochMillis = 1,
                createdEpochMillis = 1,
                isDirectory = isDirectory,
                capabilities = FileCapabilities(),
            ),
            rowIndex = id.hashCode().let { if (it < 0) -it else it },
            observedAtEpochMillis = 1_000L,
        )
    }

    private fun count(table: String): Int = countWhere(table, null)

    private fun countWhere(table: String, selection: String?): Int = runBlocking {
        database.read { db ->
            db.rawQuery(
                "SELECT COUNT(*) FROM $table${selection?.let { " WHERE $it" } ?: ""}",
                null,
            ).use { cursor ->
                cursor.moveToFirst()
                cursor.getInt(0)
            }
        }
    }

    private fun staleCount(): Int = countWhere(
        "indexed_files",
        "lifecycle_state = 'STALE_CANDIDATE'",
    )

    private companion object {
        const val TEST_DATABASE = "nexus-schema4-store-test.db"
        const val PROVIDER = "media-store"
        const val SOURCE = "source"
        const val VOLUME = "volume"
    }
}
