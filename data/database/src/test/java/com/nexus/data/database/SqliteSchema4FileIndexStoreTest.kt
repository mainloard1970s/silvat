package com.nexus.data.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import com.nexus.core.models.CoverageAccessScope
import com.nexus.core.models.DirectoryEnumerationQuality
import com.nexus.core.models.DirectoryIdentity
import com.nexus.core.models.DirectoryIndexState
import com.nexus.core.models.DirectoryScanState
import com.nexus.core.models.FileCapabilities
import com.nexus.core.models.FileHandle
import com.nexus.core.models.FileIdentity
import com.nexus.core.models.FileLocation
import com.nexus.core.models.FileLocator
import com.nexus.core.models.IndexItemMetadata
import com.nexus.core.models.IndexObservation
import com.nexus.core.models.IndexConflictState
import com.nexus.core.models.IndexSession
import com.nexus.core.models.IndexSessionState
import com.nexus.core.models.StorageUri
import com.nexus.core.models.StorageSourceAccessState
import com.nexus.core.storageapi.AcknowledgeIndexConflictRequest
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
        val committed = store.commitPage(original)
        val replay = store.commitPage(original.copy(ownership = committed.ownership))
        assertEquals(1, replay.inserted)
        assertEquals(1, count("index_page_commits"))
        val conflicting = original.copy(
            ownership = committed.ownership,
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
                ownership = completionWrite(session),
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
        val replay = store.reconcileSession(
            CompleteIndexSessionRequest(session.sessionId, session.generation, write(session)),
        )
        assertTrue(replay.reconciled)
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
                ownership = completionWrite(session),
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
        expectThrows(FileIndexException.InvalidDirectoryIdentity::class.java) {
            store.registerDirectory(
                RegisterDirectoryRequest(session.sessionId, session.generation, child, write(session)),
            )
        }
        store.commitPage(
            commit(
                session,
                observations = listOf(observation("child", isDirectory = true)),
                nextPageToken = "next",
            ),
        )
        store.commitPage(commit(session, pageIndex = 1, pageToken = "next", commitId = "root-terminal"))
        store.completeDirectory(
            DirectoryCompletion(
                sessionId = session.sessionId,
                generation = session.generation,
                directory = root,
                pageIndex = 1,
                enumerationQuality = DirectoryEnumerationQuality.COMPLETE_FLOW,
                ownership = completionWrite(session),
                consistencyClass = "SNAPSHOT_GUARANTEED",
                reconciliationEligible = true,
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
                ownership = completionWrite(session),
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
        database.writeImmediate { db -> db.execSQL("PRAGMA recursive_triggers = OFF") }
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db ->
                db.execSQL("INSERT OR REPLACE INTO index_page_commits SELECT * FROM index_page_commits")
            }
        }
        database.writeImmediate { db -> db.execSQL("PRAGMA recursive_triggers = ON") }
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db ->
                db.execSQL("INSERT OR REPLACE INTO index_page_commits SELECT * FROM index_page_commits")
            }
        }
        assertEquals(1, count("index_page_commits"))
    }

    @Test
    fun unexpiredClaimSurvivesBetweenPagesAndRejectsTakeover() = runBlocking {
        val session = startSession()
        val claim = store.claimDirectory(claimRequest(session))
        val pageOwnership = write(session).copy(
            claimFencingToken = claim.claimFencingToken,
            accessRevision = claim.accessRevision,
        )
        store.commitPage(commit(session, nextPageToken = "next", ownership = pageOwnership))
        val reentered = store.claimDirectory(claimRequest(session).copy(ownership = pageOwnership))
        assertEquals(claim.claimFencingToken, reentered.claimFencingToken)
        expectThrows(FileIndexException.InvalidState::class.java) {
            store.claimDirectory(claimRequest(session))
        }
        assertEquals(claim.claimFencingToken, currentClaimWrite(session, root).claimFencingToken)
    }

    @Test
    fun directoryCompletionRequiresExactClaimFence() = runBlocking {
        val session = startSession()
        val claim = store.claimDirectory(claimRequest(session))
        val pageOwnership = write(session).copy(
            claimFencingToken = claim.claimFencingToken,
            accessRevision = claim.accessRevision,
        )
        store.commitPage(commit(session, ownership = pageOwnership))
        val completion = DirectoryCompletion(
            sessionId = session.sessionId,
            generation = session.generation,
            directory = root,
            pageIndex = 0,
            enumerationQuality = DirectoryEnumerationQuality.COMPLETE_FLOW,
            ownership = write(session),
            consistencyClass = "SNAPSHOT_GUARANTEED",
            reconciliationEligible = true,
        )
        expectThrows(FileIndexException.InvalidState::class.java) {
            store.completeDirectory(completion)
        }
        expectThrows(FileIndexException.StaleSession::class.java) {
            store.completeDirectory(
                completion.copy(
                    ownership = pageOwnership.copy(claimFencingToken = claim.claimFencingToken + 1),
                ),
            )
        }
        store.completeDirectory(completion.copy(ownership = pageOwnership))
        assertEquals(
            com.nexus.core.models.DirectoryScanState.FULLY_SCANNED,
            store.findDirectoryState(PROVIDER, SOURCE, root.directoryKey!!)!!.state,
        )
    }

    @Test
    fun expiredClaimCanBeReplacedWithoutReusingOldFence() = runBlocking {
        val session = startSession()
        val claim = store.claimDirectory(claimRequest(session))
        val pageOwnership = write(session).copy(
            claimFencingToken = claim.claimFencingToken,
            accessRevision = claim.accessRevision,
        )
        store.commitPage(commit(session, ownership = pageOwnership))
        database.writeImmediate { db ->
            db.execSQL(
                "UPDATE index_directory_work SET claim_lease_expires_at_epoch_millis = 0 WHERE work_id = ?",
                arrayOf(claim.workId),
            )
        }
        val replacement = store.claimDirectory(claimRequest(session))
        assertTrue(replacement.claimFencingToken > claim.claimFencingToken)
        store.completeDirectory(
            DirectoryCompletion(
                sessionId = session.sessionId,
                generation = session.generation,
                directory = root,
                pageIndex = 0,
                enumerationQuality = DirectoryEnumerationQuality.COMPLETE_FLOW,
                ownership = write(session).copy(
                    claimFencingToken = replacement.claimFencingToken,
                    accessRevision = replacement.accessRevision,
                ),
                consistencyClass = "SNAPSHOT_GUARANTEED",
                reconciliationEligible = true,
            ),
        )
        assertEquals(
            com.nexus.core.models.DirectoryScanState.FULLY_SCANNED,
            store.findDirectoryState(PROVIDER, SOURCE, root.directoryKey!!)!!.state,
        )
    }

    @Test
    fun replayRejectsChangedImmutableIdentityFields() = runBlocking {
        val session = startSession()
        val baseObservation = observation("one")
        val original = commit(session, observations = listOf(baseObservation))
        val committed = store.commitPage(original)
        val mutations = listOf(
            original.copy(
                observations = listOf(baseObservation.copy(identity = baseObservation.identity.copy(schemaVersion = 2))),
            ),
            original.copy(
                observations = listOf(
                    baseObservation.copy(parentDirectory = baseObservation.parentDirectory.copy(schemaVersion = 2)),
                ),
            ),
            original.copy(
                observations = listOf(
                    baseObservation.copy(location = baseObservation.location.copy(observedAtEpochMillis = 1_001L)),
                ),
            ),
            original.copy(
                observations = listOf(baseObservation.copy(observedAtEpochMillis = 1_001L)),
            ),
            original.copy(directory = root.copy(schemaVersion = 2)),
        )
        mutations.forEach { mutation ->
            expectThrows(FileIndexException::class.java) {
                store.commitPage(mutation.copy(ownership = committed.ownership))
            }
        }
        assertEquals(1, count("index_page_commits"))
    }

    @Test
    fun replayRequiresCurrentSessionClaimAndAttemptOwnership() = runBlocking {
        val session = startSession()
        val original = commit(session)
        val committed = store.commitPage(original)
        val ownership = committed.ownership!!
        expectThrows(FileIndexException.StaleSession::class.java) {
            store.commitPage(original.copy(ownership = ownership.copy(ownerId = "other-owner")))
        }
        expectThrows(FileIndexException.StaleSession::class.java) {
            store.commitPage(
                original.copy(ownership = ownership.copy(claimFencingToken = ownership.claimFencingToken!! + 1)),
            )
        }
        expectThrows(FileIndexException.StaleSession::class.java) {
            store.commitPage(original.copy(ownership = ownership.copy(attemptId = "other-attempt")))
        }
        store.cancelSession(
            com.nexus.core.storageapi.CancelIndexSessionRequest(
                session.sessionId,
                session.generation,
                write(session),
            ),
        )
        expectThrows(FileIndexException.StaleSession::class.java) {
            store.commitPage(original.copy(ownership = ownership))
        }
    }

    @Test
    fun pageAttemptRejectsArbitraryEnumerationId() = runBlocking {
        val session = startSession()
        val claim = store.claimDirectory(claimRequest(session))
        expectThrows(FileIndexException.InvalidState::class.java) {
            createAttempt(session, claim, enumerationId = "arbitrary-enumeration")
        }
        assertEquals(0, count("index_page_attempts"))
    }

    @Test
    fun completedSessionRejectsAccessRefresh() = runBlocking {
        val session = startSession()
        store.commitPage(commit(session))
        store.completeDirectory(
            DirectoryCompletion(
                sessionId = session.sessionId,
                generation = session.generation,
                directory = root,
                pageIndex = 0,
                enumerationQuality = DirectoryEnumerationQuality.COMPLETE_FLOW,
                ownership = completionWrite(session),
                consistencyClass = "SNAPSHOT_GUARANTEED",
                reconciliationEligible = true,
            ),
        )
        val completed = store.completeSession(
            CompleteIndexSessionRequest(session.sessionId, session.generation, write(session)),
        )
        assertEquals(IndexSessionState.COMPLETED, completed.session.state)
        expectThrows(FileIndexException.InvalidState::class.java) {
            store.refreshAccessSnapshot(refreshRequest(session, expectedAccessRevision = 1L))
        }
    }

    @Test
    fun accessPointerAndSnapshotGuardsRejectRawCorruption() = runBlocking {
        val session = startSession()
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db ->
                db.execSQL(
                    "UPDATE index_session_access SET access_revision = 0 WHERE session_id = ?",
                    arrayOf(session.sessionId),
                )
            }
        }
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db ->
                db.execSQL(
                    "UPDATE index_session_access SET access_revision = 2 WHERE session_id = ?",
                    arrayOf(session.sessionId),
                )
            }
        }
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db ->
                db.execSQL(
                    "INSERT INTO index_session_access_snapshots (" +
                        "session_id, generation, access_revision, access_state, coverage_granted, " +
                        "coverage_root_directory_key, coverage_requested_scope, created_at_epoch_millis) " +
                        "VALUES (?, ?, 2, 'ACCESSIBLE', 1, 'other-root', 'UNKNOWN', 1)",
                    arrayOf(session.sessionId, session.generation.toString()),
                )
            }
        }
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db ->
                db.execSQL(
                    "INSERT INTO index_session_access_snapshots (" +
                        "session_id, generation, access_revision, access_state, coverage_granted, " +
                        "coverage_root_directory_key, coverage_requested_scope, created_at_epoch_millis) " +
                        "VALUES (?, ?, 3, 'ACCESSIBLE', 1, ?, 'UNKNOWN', 1)",
                    arrayOf(session.sessionId, session.generation.toString(), root.directoryKey),
                )
            }
        }
        assertEquals(1, count("index_session_access_snapshots"))
        assertEquals(1L, database.read { db ->
            db.rawQuery("SELECT access_revision FROM index_session_access", null).use { cursor ->
                cursor.moveToFirst()
                cursor.getLong(0)
            }
        })
    }

    @Test
    fun identityConflictHistoryRejectsReplacementAndSupportsAcknowledgment() = runBlocking {
        val session = startSession()
        database.writeImmediate { db ->
            db.execSQL(
                "INSERT INTO index_identity_conflicts (" +
                    "conflict_id, session_id, generation, provider_id, source_id, reason, state, " +
                    "created_at_epoch_millis) VALUES ('raw-conflict', ?, ?, ?, ?, 'LOCATION_COLLISION', 'OPEN', 1)",
                arrayOf(
                    session.sessionId,
                    session.generation.toString(),
                    PROVIDER,
                    SOURCE,
                ),
            )
        }
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db ->
                db.execSQL("INSERT OR REPLACE INTO index_identity_conflicts SELECT * FROM index_identity_conflicts")
            }
        }
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db ->
                db.execSQL("UPDATE index_identity_conflicts SET provider_id = 'other' WHERE conflict_id = 'raw-conflict'")
            }
        }
        val acknowledged = store.acknowledgeIdentityConflict(
            AcknowledgeIndexConflictRequest("raw-conflict", write(session)),
        )
        assertEquals(IndexConflictState.ACKNOWLEDGED, acknowledged.state)
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db ->
                db.execSQL("UPDATE index_identity_conflicts SET state = 'OPEN' WHERE conflict_id = 'raw-conflict'")
            }
        }
        assertEquals(1, count("index_identity_conflicts"))
    }

    @Test
    fun revokedAccessSnapshotIsNotReportedAsAccessibleCoverage() = runBlocking {
        val session = startSession()
        store.commitPage(commit(session))
        store.completeDirectory(
            DirectoryCompletion(
                sessionId = session.sessionId,
                generation = session.generation,
                directory = root,
                pageIndex = 0,
                enumerationQuality = DirectoryEnumerationQuality.COMPLETE_FLOW,
                ownership = completionWrite(session),
                consistencyClass = "SNAPSHOT_GUARANTEED",
                reconciliationEligible = true,
            ),
        )
        store.refreshAccessSnapshot(
            refreshRequest(session, expectedAccessRevision = 1L).copy(
                accessState = StorageSourceAccessState.PERMISSION_REVOKED,
            ),
        )
        val coverage = store.coverage(PROVIDER, SOURCE)
        assertFalse(coverage.sourceAccessible)
        assertFalse(coverage.scopedEnumerationComplete)
    }

    @Test
    fun initialPageWithTokenIsRejectedBeforePersistence() = runBlocking {
        val session = startSession()
        expectThrows(FileIndexException.IncompatibleResume::class.java) {
            store.commitPage(commit(session, pageToken = "not-initial"))
        }
        assertEquals(0, count("index_page_commits"))
        assertEquals(0, count("index_page_attempts"))
    }

    @Test
    fun rawSqlCannotForgeNonRootScopeProof() = runBlocking {
        val session = startSession()
        store.commitPage(
            commit(
                session,
                observations = listOf(observation("child", isDirectory = true)),
                nextPageToken = "next",
            ),
        )
        val childKey = database.read { db ->
            db.rawQuery(
                "SELECT directory_key FROM index_directory_work WHERE scope_proven = 0",
                null,
            ).use { cursor -> cursor.moveToFirst(); cursor.getString(0) }
        }
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db ->
                db.execSQL(
                    "UPDATE index_directory_work SET scope_proven = 1 WHERE directory_key = ?",
                    arrayOf(childKey),
                )
            }
        }
    }

    @Test
    fun coverageDoesNotUseHistoricalSessionDirectoryRows() = runBlocking {
        val first = startSession()
        val other = DirectoryIdentity.providerDirectory(PROVIDER, SOURCE, VOLUME, "historical-child")
        database.writeImmediate { db ->
            db.insertOrThrow(
                "directory_index_states",
                null,
                SqliteFileIndexMapper.directoryValues(
                    DirectoryIndexState(
                        directory = other,
                        sessionId = first.sessionId,
                        generation = first.generation,
                        state = DirectoryScanState.FULLY_SCANNED,
                        enumerationQuality = DirectoryEnumerationQuality.COMPLETE_FLOW,
                        updatedAtEpochMillis = 1_000L,
                    ),
                ),
            )
        }
        store.cancelSession(
            com.nexus.core.storageapi.CancelIndexSessionRequest(
                first.sessionId,
                first.generation,
                write(first),
            ),
        )
        startSession()
        val coverage = store.coverage(PROVIDER, SOURCE)
        assertEquals(1, coverage.directoriesDiscovered)
        assertFalse(coverage.scopedEnumerationComplete)
    }

    @Test
    fun busyIndependentConnectionRetriesWithoutPartialCommit() = runBlocking {
        val session = startSession()
        val other = SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(TEST_DATABASE), null)
        var begun = false
        try {
            other.beginTransactionNonExclusive()
            begun = true
            other.execSQL(
                "UPDATE index_sessions SET updated_at_epoch_millis = updated_at_epoch_millis " +
                    "WHERE session_id = ?",
                arrayOf(session.sessionId),
            )
            expectThrows(FileIndexException.PersistenceFailure::class.java) {
                store.commitPage(commit(session, commitId = "busy-commit"))
            }
        } finally {
            if (begun) other.endTransaction()
            other.close()
        }
        assertEquals(0, count("index_page_commits"))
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
        return runBlocking { store.bootstrapAccessSnapshotForTest(refreshRequest(session)) }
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

    private fun currentClaimWrite(session: IndexSession, directory: DirectoryIdentity): IndexWriteOwnership {
        val base = write(session)
        val claim = runBlocking { database.read { db ->
            db.rawQuery(
                "SELECT claim_owner_id, claim_fencing_token, access_revision FROM index_directory_work " +
                    "WHERE session_id = ? AND generation = ? AND directory_key = ?",
                arrayOf(session.sessionId, session.generation.toString(), directory.directoryKey),
            ).use { cursor ->
                if (!cursor.moveToFirst() || cursor.isNull(0)) {
                    null
                } else {
                    Triple(
                        cursor.getString(0),
                        cursor.getLong(1),
                        if (cursor.isNull(2)) null else cursor.getLong(2),
                    )
                }
            }
        } }
        return if (claim == null) {
            base
        } else {
            base.copy(
                ownerId = claim.first,
                claimFencingToken = claim.second,
                accessRevision = claim.third ?: 1L,
            )
        }
    }

    private fun completionWrite(session: IndexSession, directory: DirectoryIdentity = root): IndexWriteOwnership {
        val current = currentClaimWrite(session, directory)
        if (current.claimFencingToken != null) return current
        val claim = runBlocking {
            store.claimDirectory(
                ClaimDirectoryRequest(
                    sessionId = session.sessionId,
                    generation = session.generation,
                    directory = directory,
                    ownership = write(session),
                ),
            )
        }
        return write(session).copy(
            claimFencingToken = claim.claimFencingToken,
            accessRevision = claim.accessRevision,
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
        enumerationId: String = claim.enumerationId,
    ) = runBlocking {
        store.createPageAttempt(
            CreatePageAttemptRequest(
                sessionId = session.sessionId,
                generation = session.generation,
                workId = claim.workId,
                directory = root,
                enumerationId = enumerationId,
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
        ownership: IndexWriteOwnership? = null,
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
        ownership = ownership ?: currentClaimWrite(session, root),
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
