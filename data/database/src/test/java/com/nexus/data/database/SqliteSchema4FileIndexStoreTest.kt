package com.nexus.data.database

import android.content.ContentValues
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
import com.nexus.core.models.StorageSourceDescriptor
import com.nexus.core.models.StorageSourceKind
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
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db ->
                db.execSQL(
                    "UPDATE index_source_runtime SET fencing_token = 999999 WHERE provider_id = ? AND source_id = ?",
                    arrayOf(PROVIDER, SOURCE),
                )
            }
        }
        val cancelledAgain = store.cancelSession(
            com.nexus.core.storageapi.CancelIndexSessionRequest(
                resumed.sessionId,
                resumed.generation,
                write(resumed),
            ),
        )
        store.resumeSession(
            ResumeIndexSessionRequest(
                resumed.sessionId,
                expectedOwnership = cancelledAgain.ownership,
            ),
        )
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
        assertEquals(committed.inserted, replay.inserted)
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
    fun completedReconciliationReplayRequiresOriginalOwnershipAndRuntime() = runBlocking {
        val session = startSession()
        store.commitPage(commit(session, commitId = "replay-proof"))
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
        val original = CompleteIndexSessionRequest(
            session.sessionId,
            session.generation,
            write(session),
        )
        assertTrue(store.reconcileSession(original).reconciled)
        expectThrows(FileIndexException.InvalidState::class.java) {
            store.reconcileSession(original.copy(ownership = null))
        }
        expectThrows(FileIndexException.StaleSession::class.java) {
            store.reconcileSession(original.copy(ownership = write(session).copy(ownerId = "other-owner")))
        }
        expectThrows(FileIndexException.StaleSession::class.java) {
            store.reconcileSession(
                original.copy(
                    ownership = write(session).copy(sessionFencingToken = write(session).sessionFencingToken + 1),
                ),
            )
        }
        assertFalse(store.reconcileSession(original.copy(reconciliationProofId = "forged-proof")).reconciled)
        startSession()
        expectThrows(FileIndexException.StaleSession::class.java) {
            store.reconcileSession(original)
        }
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
                    "INSERT INTO index_page_commits (" +
                        "commit_id, session_id, generation, directory_key, page_index, page_token, " +
                        "next_page_token, token_version, committed_at_epoch_millis, attempt_id, work_id, " +
                        "enumeration_id, input_token, input_token_version, page_size, payload_hash, " +
                        "canonical_serialization_version, session_fencing_token, claim_fencing_token, " +
                        "access_revision, directory_identity_kind, provider_directory_id, volume_id, " +
                        "directory_schema_version) SELECT " +
                        "'bad-binding', session_id, generation, directory_key, page_index, page_token, " +
                        "next_page_token, token_version, committed_at_epoch_millis, attempt_id, " +
                        "'wrong-work', enumeration_id, input_token, input_token_version, page_size, " +
                        "payload_hash, canonical_serialization_version, session_fencing_token, " +
                        "claim_fencing_token, access_revision, directory_identity_kind, " +
                        "provider_directory_id, volume_id, directory_schema_version FROM index_page_commits",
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
        expectThrows(FileIndexException.StaleSession::class.java) {
            store.completeDirectory(
                completion.copy(
                    ownership = pageOwnership.copy(claimFencingToken = claim.claimFencingToken - 1),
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
        expectThrows(FileIndexException.StaleSession::class.java) {
            store.completeDirectory(
                DirectoryCompletion(
                    sessionId = session.sessionId,
                    generation = session.generation,
                    directory = root,
                    pageIndex = 0,
                    enumerationQuality = DirectoryEnumerationQuality.COMPLETE_FLOW,
                    ownership = pageOwnership,
                    consistencyClass = "SNAPSHOT_GUARANTEED",
                    reconciliationEligible = true,
                ),
            )
        }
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
    fun replayRejectsDifferentActiveAttempt() = runBlocking {
        val session = startSession()
        val original = commit(session)
        val committed = store.commitPage(original)
        val claim = store.claimDirectory(claimRequest(session).copy(ownership = committed.ownership!!))
        createAttempt(session, claim)
        expectThrows(FileIndexException.StaleSession::class.java) {
            store.commitPage(original.copy(ownership = committed.ownership))
        }
        assertEquals(1, count("index_page_commits"))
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
    fun rawAttemptWithMismatchedEnumerationIsRejected() = runBlocking {
        val session = startSession()
        val claim = store.claimDirectory(claimRequest(session))
        val attempt = createAttempt(session, claim)
        val values = database.read { db ->
            ContentValues().also { copy ->
                db.query(
                    "index_page_attempts",
                    null,
                    "attempt_id = ?",
                    arrayOf(attempt.attemptId),
                    null,
                    null,
                    null,
                    "1",
                ).use { cursor ->
                    check(cursor.moveToFirst())
                    for (index in 0 until cursor.columnCount) {
                        val name = cursor.getColumnName(index)
                        when {
                            cursor.isNull(index) -> copy.putNull(name)
                            else -> copy.put(name, cursor.getString(index))
                        }
                    }
                }
            }
        }
        values.put("attempt_id", "raw-wrong-enumeration")
        values.put("enumeration_id", "wrong-enumeration")
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db -> db.insertOrThrow("index_page_attempts", null, values) }
        }
        assertEquals(1, count("index_page_attempts"))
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

    @Test
    fun transactionBodyFailureRollsBackWithoutRetry() = runBlocking {
        val session = startSession()
        val before = database.read { db ->
            db.rawQuery(
                "SELECT updated_at_epoch_millis FROM index_sessions WHERE session_id = ?",
                arrayOf(session.sessionId),
            ).use { cursor ->
                check(cursor.moveToFirst())
                cursor.getLong(0)
            }
        }
        var attempts = 0
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db ->
                attempts++
                db.execSQL(
                    "UPDATE index_sessions SET updated_at_epoch_millis = updated_at_epoch_millis + 1 " +
                        "WHERE session_id = ?",
                    arrayOf(session.sessionId),
                )
                throw SQLiteException("non-busy body failure")
            }
        }
        assertEquals(1, attempts)
        val after = database.read { db ->
            db.rawQuery(
                "SELECT updated_at_epoch_millis FROM index_sessions WHERE session_id = ?",
                arrayOf(session.sessionId),
            ).use { cursor ->
                check(cursor.moveToFirst())
                cursor.getLong(0)
            }
        }
        assertEquals(before, after)
    }

    @Test
    fun claimLeaseExpiryAfterReceiveRejectsCommit() = runBlocking {
        val session = startSession()
        val claim = store.claimDirectory(claimRequest(session))
        val attempt = createAttempt(session, claim)
        val ownership = attemptOwnership(session, claim, attempt.attemptId)
        store.receivePageAttempt(ReceivePageAttemptRequest(attempt.attemptId, ownership))
        database.writeImmediate { db ->
            db.execSQL(
                "UPDATE index_directory_work SET claim_lease_expires_at_epoch_millis = 0 " +
                    "WHERE work_id = ?",
                arrayOf(claim.workId),
            )
        }
        expectThrows(FileIndexException.StaleSession::class.java) {
            store.commitPage(commit(session, ownership = ownership))
        }
        assertEquals(0, count("index_page_commits"))
    }

    @Test
    fun claimLeaseExpiryBetweenNonterminalPagesRejectsNextPage() = runBlocking {
        val session = startSession()
        val claim = store.claimDirectory(claimRequest(session))
        val pageOwnership = write(session).copy(
            claimFencingToken = claim.claimFencingToken,
            accessRevision = claim.accessRevision,
        )
        store.commitPage(commit(session, nextPageToken = "next", ownership = pageOwnership))
        database.writeImmediate { db ->
            db.execSQL(
                "UPDATE index_directory_work SET claim_lease_expires_at_epoch_millis = 0 " +
                    "WHERE work_id = ?",
                arrayOf(claim.workId),
            )
        }
        expectThrows(FileIndexException.StaleSession::class.java) {
            store.claimDirectory(claimRequest(session).copy(ownership = pageOwnership))
        }
        expectThrows(FileIndexException.StaleSession::class.java) {
            store.commitPage(
                commit(
                    session,
                    pageIndex = 1,
                    pageToken = "next",
                    commitId = "after-claim-expiry",
                    ownership = pageOwnership,
                ),
            )
        }
        assertEquals(1, count("index_page_commits"))
    }

    @Test
    fun claimTakeoverRejectsFormerOwnerCommit() = runBlocking {
        val session = startSession()
        val claim = store.claimDirectory(claimRequest(session))
        val attempt = createAttempt(session, claim)
        val ownership = attemptOwnership(session, claim, attempt.attemptId)
        store.receivePageAttempt(ReceivePageAttemptRequest(attempt.attemptId, ownership))
        database.writeImmediate { db ->
            db.execSQL(
                "UPDATE index_directory_work SET claim_lease_expires_at_epoch_millis = 0 " +
                    "WHERE work_id = ?",
                arrayOf(claim.workId),
            )
        }
        val replacement = store.claimDirectory(claimRequest(session))
        assertTrue(replacement.claimFencingToken > claim.claimFencingToken)
        expectThrows(FileIndexException.StaleSession::class.java) {
            store.commitPage(commit(session, ownership = ownership))
        }
        assertEquals(0, count("index_page_commits"))
    }

    @Test
    fun reorderedIdenticalObservationsReplayAndChangedContentFails() = runBlocking {
        val session = startSession()
        val first = observation("one").copy(rowIndex = 1)
        val second = observation("two").copy(rowIndex = 2)
        val original = commit(session, observations = listOf(first, second))
        val committed = store.commitPage(original)
        val replay = store.commitPage(
            original.copy(observations = listOf(second, first), ownership = committed.ownership),
        )
        assertEquals(committed.inserted, replay.inserted)
        assertEquals(1, count("index_page_commits"))
        assertEquals(2, count("index_observations"))
        val changed = second.copy(metadata = second.metadata.copy(displayName = "changed"))
        expectThrows(FileIndexException.IdentityConflict::class.java) {
            store.commitPage(
                original.copy(
                    observations = listOf(changed, first),
                    ownership = committed.ownership,
                ),
            )
        }
        assertEquals(1, count("index_page_commits"))
    }

    @Test
    fun updateOrReplaceCannotDeleteCommittedAttemptHistory() = runBlocking {
        val session = startSession()
        val claim = store.claimDirectory(claimRequest(session))
        val attempt = createAttempt(session, claim)
        val ownership = attemptOwnership(session, claim, attempt.attemptId)
        store.receivePageAttempt(ReceivePageAttemptRequest(attempt.attemptId, ownership))
        val originalCommit = commit(session, ownership = ownership)
        store.commitPage(originalCommit)
        val replacementValues = database.read { db ->
            ContentValues().also { values ->
                db.query(
                    "index_page_attempts",
                    null,
                    "attempt_id = ?",
                    arrayOf(attempt.attemptId),
                    null,
                    null,
                    null,
                    "1",
                ).use { cursor ->
                    check(cursor.moveToFirst())
                    for (index in 0 until cursor.columnCount) {
                        val name = cursor.getColumnName(index)
                        when {
                            name == "attempt_id" -> values.put(name, "second-attempt")
                            name == "state" -> values.put(name, "CREATED")
                            cursor.isNull(index) -> values.putNull(name)
                            else -> values.put(name, cursor.getString(index))
                        }
                    }
                }
            }
        }
        database.writeImmediate { db ->
            db.insertOrThrow("index_page_attempts", null, replacementValues)
        }
        suspend fun rowSnapshot(table: String, idColumn: String, id: String): List<String> = database.read { db ->
            db.query(table, null, "$idColumn = ?", arrayOf(id), null, null, null, "1").use { cursor ->
                check(cursor.moveToFirst())
                (0 until cursor.columnCount).map { index ->
                    val name = cursor.getColumnName(index)
                    val value = if (cursor.isNull(index)) "<null>" else cursor.getString(index)
                    "$name=$value"
                }
            }
        }
        val committedAttemptBefore = rowSnapshot("index_page_attempts", "attempt_id", attempt.attemptId)
        val committedPageBefore = rowSnapshot("index_page_commits", "commit_id", originalCommit.commitId)
        for (setting in listOf("OFF", "ON")) {
            database.writeImmediate { db -> db.execSQL("PRAGMA recursive_triggers = $setting") }
            expectThrows(SQLiteException::class.java) {
                database.writeImmediate { db ->
                    db.execSQL(
                        "UPDATE OR REPLACE index_page_attempts SET state = 'COMMITTED' " +
                            "WHERE attempt_id = 'second-attempt'",
                    )
                }
            }
        }
        assertEquals(2, count("index_page_attempts"))
        assertEquals(1, countWhere("index_page_attempts", "state = 'COMMITTED'"))
        assertEquals(committedAttemptBefore, rowSnapshot("index_page_attempts", "attempt_id", attempt.attemptId))
        assertEquals(committedPageBefore, rowSnapshot("index_page_commits", "commit_id", originalCommit.commitId))
    }

    @Test
    fun rawSqlCannotAcknowledgeConflictWithoutCurrentProof() = runBlocking {
        val session = startSession()
        database.writeImmediate { db ->
            db.execSQL(
                "INSERT INTO index_identity_conflicts (" +
                    "conflict_id, session_id, generation, provider_id, source_id, reason, state, " +
                    "created_at_epoch_millis) VALUES ('raw-round2', ?, ?, ?, ?, " +
                    "'LOCATION_COLLISION', 'OPEN', 1)",
                arrayOf(session.sessionId, session.generation.toString(), PROVIDER, SOURCE),
            )
        }
        database.writeImmediate { db ->
            db.execSQL(
                "INSERT INTO index_identity_conflicts (" +
                    "conflict_id, session_id, generation, provider_id, source_id, reason, state, " +
                    "created_at_epoch_millis) VALUES ('other-round2', ?, ?, ?, ?, " +
                    "'LOCATION_COLLISION', 'OPEN', 1)",
                arrayOf(session.sessionId, session.generation.toString(), PROVIDER, SOURCE),
            )
        }
        for (setting in listOf("OFF", "ON")) {
            database.writeImmediate { db -> db.execSQL("PRAGMA recursive_triggers = $setting") }
            expectThrows(SQLiteException::class.java) {
                database.writeImmediate { db ->
                    db.execSQL(
                        "UPDATE index_identity_conflicts SET state = 'ACKNOWLEDGED' " +
                            "WHERE conflict_id = 'raw-round2'",
                    )
                }
            }
            expectThrows(SQLiteException::class.java) {
                database.writeImmediate { db ->
                    db.execSQL("INSERT OR REPLACE INTO index_identity_conflicts SELECT * FROM index_identity_conflicts")
                }
            }
            expectThrows(SQLiteException::class.java) {
                database.writeImmediate { db ->
                    db.execSQL(
                        "UPDATE OR REPLACE index_identity_conflicts SET conflict_id = 'other-round2' " +
                            "WHERE conflict_id = 'raw-round2'",
                    )
                }
            }
            expectThrows(SQLiteException::class.java) {
                database.writeImmediate { db ->
                    db.execSQL(
                        "UPDATE OR REPLACE index_identity_conflicts SET session_id = 'other-session' " +
                            "WHERE conflict_id = 'raw-round2'",
                    )
                }
            }
            expectThrows(SQLiteException::class.java) {
                database.writeImmediate { db ->
                    db.execSQL(
                        "UPDATE OR REPLACE index_identity_conflicts SET provider_id = 'other-provider' " +
                            "WHERE conflict_id = 'raw-round2'",
                    )
                }
            }
        }
        assertEquals(2, count("index_identity_conflicts"))
        val acknowledged = store.acknowledgeIdentityConflict(
            AcknowledgeIndexConflictRequest("raw-round2", write(session)),
        )
        assertEquals(IndexConflictState.ACKNOWLEDGED, acknowledged.state)
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db ->
                db.execSQL(
                    "UPDATE index_identity_conflicts SET state = 'OPEN' " +
                        "WHERE conflict_id = 'raw-round2'",
                )
            }
        }
    }

    @Test
    fun descriptorRevocationOverridesCompletedSessionCoverage() = runBlocking {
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
        assertTrue(
            store.completeSession(
                CompleteIndexSessionRequest(session.sessionId, session.generation, write(session)),
            ).reconciled,
        )
        SqliteStorageSourceDescriptorStore(database).upsert(
            StorageSourceDescriptor(
                sourceId = SOURCE,
                providerId = PROVIDER,
                kind = StorageSourceKind.COLLECTION,
                volumeId = VOLUME,
                lastSuccessfulAccessCheckEpochMillis = 4_000_000_000_000L,
                lastAccessState = StorageSourceAccessState.PERMISSION_REVOKED,
            ),
        )
        val coverage = store.coverage(PROVIDER, SOURCE)
        assertFalse(coverage.sourceAccessible)
        assertFalse(coverage.scopedEnumerationComplete)
        assertEquals(StorageSourceAccessState.PERMISSION_REVOKED, coverage.descriptorAccessState)
        assertEquals(StorageSourceAccessState.PERMISSION_REVOKED, coverage.currentAccessState)
        assertFalse(coverage.liveAuthorizationVerified)
    }

    @Test
    fun fileObservedInAnotherDirectoryIsNotMarkedMissingByScanOrder() = runBlocking {
        val session = startSession()
        store.commitPage(commit(session))
        database.writeImmediate { db ->
            for ((recordId, displayName) in listOf("protected-record" to "name-protected", "missing-record" to "name-missing")) {
                db.execSQL(
                    "INSERT INTO indexed_files (" +
                        "record_id, provider_id, source_id, identity_schema_version, identity_kind, " +
                        "is_directory, capabilities, unknown_metadata_fields, lifecycle_state, " +
                        "first_observed_at_epoch_millis, last_observed_at_epoch_millis, " +
                        "last_session_generation, parent_directory_key, display_name) " +
                        "VALUES (?, ?, ?, 1, 'UNKNOWN', 0, 'UNKNOWN,UNKNOWN,UNKNOWN,UNKNOWN', '', " +
                        "'CURRENT', 1, 1, 0, ?, ?)",
                    arrayOf(recordId, PROVIDER, SOURCE, root.directoryKey, displayName),
                )
            }
            db.execSQL(
                "INSERT INTO index_observations (" +
                    "observation_id, session_id, generation, directory_key, page_index, row_index, " +
                    "record_id, volume_id, observed_at_epoch_millis, disposition) " +
                    "SELECT 'cross-directory-observation', ?, ?, 'another-directory', " +
                    "99, 99, record_id, volume_id, last_observed_at_epoch_millis, 'MOVED' " +
                    "FROM indexed_files WHERE record_id = 'protected-record'",
                arrayOf(session.sessionId, session.generation.toString()),
            )
        }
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
        store.completeSession(
            CompleteIndexSessionRequest(session.sessionId, session.generation, write(session)),
        )
        suspend fun lifecycle(displayName: String): String = database.read { db ->
            db.rawQuery(
                "SELECT lifecycle_state FROM indexed_files WHERE display_name = ?",
                arrayOf(displayName),
            ).use { cursor ->
                check(cursor.moveToFirst())
                cursor.getString(0)
            }
        }
        assertEquals("CURRENT", lifecycle("name-protected"))
        assertEquals("STALE_CANDIDATE", lifecycle("name-missing"))
        assertEquals(1, staleCount())
    }

    @Test
    fun updateOrReplaceCannotDeleteIndexedFileHistory() = runBlocking {
        val session = startSession()
        store.commitPage(
            commit(session, observations = listOf(observation("one"), observation("two"))),
        )
        val rows = database.read { db ->
            db.rawQuery(
                "SELECT record_id, provider_identity_key FROM indexed_files " +
                    "WHERE record_id IS NOT NULL ORDER BY record_id",
                null,
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(cursor.getString(0) to cursor.getString(1))
                }
            }
        }
        assertEquals(2, rows.size)
        val replacementValues = database.read { db ->
            ContentValues().also { values ->
                db.query(
                    "indexed_files",
                    null,
                    "record_id = ?",
                    arrayOf(rows[0].first),
                    null,
                    null,
                    null,
                    "1",
                ).use { cursor ->
                    check(cursor.moveToFirst())
                    for (index in 0 until cursor.columnCount) {
                        val name = cursor.getColumnName(index)
                        if (cursor.isNull(index)) values.putNull(name) else values.put(name, cursor.getString(index))
                    }
                }
            }
        }
        replacementValues.put("record_id", "replacement-record")
        for (setting in listOf("OFF", "ON")) {
            database.writeImmediate { db -> db.execSQL("PRAGMA recursive_triggers = $setting") }
            expectThrows(SQLiteException::class.java) {
                database.writeImmediate { db ->
                    db.execSQL(
                        "UPDATE OR REPLACE indexed_files SET record_id = ? WHERE record_id = ?",
                        arrayOf(rows[1].first, rows[0].first),
                    )
                }
            }
            expectThrows(SQLiteException::class.java) {
                database.writeImmediate { db ->
                    db.execSQL(
                        "UPDATE OR REPLACE indexed_files SET provider_identity_key = ? " +
                            "WHERE record_id = ?",
                        arrayOf(rows[1].second, rows[0].first),
                    )
                }
            }
            expectThrows(SQLiteException::class.java) {
                database.writeImmediate { db ->
                    db.insertWithOnConflict(
                        "indexed_files",
                        null,
                        replacementValues,
                        SQLiteDatabase.CONFLICT_REPLACE,
                    )
                }
            }
        }
        assertEquals(2, count("indexed_files"))
        val remaining = database.read { db ->
            db.rawQuery(
                "SELECT record_id, provider_identity_key FROM indexed_files " +
                    "WHERE record_id IS NOT NULL ORDER BY record_id",
                null,
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(cursor.getString(0) to cursor.getString(1))
                }
            }
        }
        assertEquals(rows, remaining)
    }

    @Test
    fun rawSqlCannotForgeReconciliationProofWithoutEligibleEvidence() = runBlocking {
        val session = startSession()
        val ownership = session.ownership!!
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db ->
                db.execSQL(
                    "INSERT INTO index_reconciliation_runs (" +
                        "proof_id, session_id, generation, proof_version, original_session_fencing_token, " +
                        "original_owner_id, terminal_session_fencing_token, terminal_runtime_fencing_token, " +
                        "access_revision, root_directory_key, requested_scope, result, created_at_epoch_millis) " +
                        "VALUES ('forged-proof', ?, ?, 1, ?, ?, ?, ?, 1, ?, ?, 'COMPLETED', 1)",
                    arrayOf(
                        session.sessionId,
                        session.generation.toString(),
                        ownership.fencingToken.toString(),
                        ownership.ownerId!!,
                        (ownership.fencingToken + 1).toString(),
                        (ownership.fencingToken + 1).toString(),
                        root.directoryKey,
                        session.accessScope.name,
                    ),
                )
            }
        }
        assertEquals(0, count("index_reconciliation_runs"))
    }

    @Test
    fun rawSqlCannotCompleteAfterEvidenceBecomesIneligible() = runBlocking {
        val session = startSession()
        store.commitPage(commit(session, commitId = "eligible-raw-proof"))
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
        val ownership = session.ownership!!
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db ->
                db.execSQL(
                    "INSERT INTO index_reconciliation_runs (" +
                        "proof_id, session_id, generation, proof_version, original_session_fencing_token, " +
                        "original_owner_id, terminal_session_fencing_token, terminal_runtime_fencing_token, " +
                        "access_revision, root_directory_key, requested_scope, result, created_at_epoch_millis) " +
                        "VALUES ('raw-proof', ?, ?, 1, ?, ?, ?, ?, 1, ?, ?, 'COMPLETED', 1)",
                    arrayOf(
                        session.sessionId,
                        session.generation.toString(),
                        ownership.fencingToken.toString(),
                        ownership.ownerId!!,
                        (ownership.fencingToken + 1).toString(),
                        (ownership.fencingToken + 1).toString(),
                        root.directoryKey,
                        session.accessScope.name,
                    ),
                )
                db.execSQL(
                    "INSERT INTO index_identity_conflicts (" +
                        "conflict_id, session_id, generation, provider_id, source_id, reason, state, " +
                        "created_at_epoch_millis) VALUES ('raw-open-conflict', ?, ?, ?, ?, " +
                        "'LOCATION_COLLISION', 'OPEN', 1)",
                    arrayOf(session.sessionId, session.generation.toString(), PROVIDER, SOURCE),
                )
                db.execSQL(
                    "UPDATE index_sessions SET state = 'COMPLETED', fencing_token = ?, " +
                        "owner_id = NULL, lease_expires_at_epoch_millis = NULL, " +
                        "reconciliation_result = 'COMPLETED', reconciliation_proof_id = 'raw-proof' " +
                        "WHERE session_id = ?",
                    arrayOf((ownership.fencingToken + 1).toString(), session.sessionId),
                )
            }
        }
        assertEquals(0, count("index_reconciliation_runs"))
        assertEquals(0, count("index_identity_conflicts"))
        assertEquals(IndexSessionState.RUNNING, store.findSession(session.sessionId)!!.state)
    }

    @Test
    fun rawSqlCannotClassifyStaleWithoutReconciliationProof() = runBlocking {
        val session = startSession()
        store.commitPage(commit(session, observations = listOf(observation("protected"))))
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db ->
                db.execSQL("UPDATE indexed_files SET lifecycle_state = 'STALE_CANDIDATE'")
            }
        }
        assertEquals(0, staleCount())
    }

    @Test
    fun newerSnapshotWithoutPointerAdvanceFailsClosed() = runBlocking {
        val session = startSession()
        database.writeImmediate { db ->
            db.execSQL(
                "INSERT INTO index_session_access_snapshots (" +
                    "session_id, generation, access_revision, access_state, coverage_granted, " +
                    "coverage_root_directory_key, coverage_requested_scope, created_at_epoch_millis) " +
                    "SELECT session_id, generation, 2, access_state, coverage_granted, " +
                    "coverage_root_directory_key, coverage_requested_scope, created_at_epoch_millis " +
                    "FROM index_session_access_snapshots WHERE access_revision = 1",
                emptyArray<String>(),
            )
        }
        expectThrows(FileIndexException.IncompatibleResume::class.java) {
            store.commitPage(commit(session, commitId = "stale-pointer-commit"))
        }
        assertEquals(0, count("index_page_commits"))
    }

    @Test
    fun round3ProviderRootUsesCanonicalIdentity() = runBlocking {
        val directory = DirectoryIdentity.providerDirectory(PROVIDER, SOURCE, VOLUME, "root")
        val session = store.startSession(
            StartIndexSessionRequest(PROVIDER, SOURCE, rootDirectory = directory),
        )
        val storedKey = database.read { db ->
            db.rawQuery(
                "SELECT root_directory_key FROM index_session_roots WHERE session_id = ? AND generation = ?",
                arrayOf(session.sessionId, session.generation.toString()),
            ).use { cursor ->
                check(cursor.moveToFirst())
                cursor.getString(0)
            }
        }
        assertEquals(directory.directoryKey, storedKey)
    }

    @Test
    fun round3LegacyNullNullPageChainCannotReconcile() = runBlocking {
        val session = startSession()
        val claim = store.claimDirectory(claimRequest(session))
        val attempt = createAttempt(session, claim, nextPageToken = "next")
        val ownership = attemptOwnership(session, claim, attempt.attemptId)
        store.receivePageAttempt(ReceivePageAttemptRequest(attempt.attemptId, ownership))
        val sourceCommit = commit(
            session,
            commitId = "chain-source",
            nextPageToken = "next",
            ownership = ownership,
        )
        store.commitPage(sourceCommit)
        val triggerNames = database.read { db ->
            db.rawQuery("SELECT name FROM sqlite_master WHERE type = 'trigger'", null).use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
        }
        database.writeImmediate { db -> triggerNames.forEach { db.execSQL("DROP TRIGGER $it") } }
        database.writeImmediate { db ->
            fun columns(table: String): List<String> = db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(1)) }
            }
            fun copyRow(table: String, sourceIdColumn: String, sourceId: String, changes: Map<String, String>) {
                val columns = columns(table)
                val selected = columns.joinToString { changes[it] ?: it }
                db.execSQL(
                    "INSERT INTO $table (${columns.joinToString()}) SELECT $selected FROM $table " +
                        "WHERE $sourceIdColumn = ?",
                    arrayOf(sourceId),
                )
            }
            copyRow(
                "index_page_attempts", "attempt_id", attempt.attemptId,
                mapOf(
                    "attempt_id" to "'attempt-null-link'", "page_index" to "1",
                    "input_token" to "NULL", "state" to "'COMMITTED'",
                ),
            )
            copyRow(
                "index_page_commits", "commit_id", sourceCommit.commitId,
                mapOf(
                    "commit_id" to "'commit-null-link'", "page_index" to "1",
                    "page_token" to "NULL", "next_page_token" to "NULL",
                    "attempt_id" to "'attempt-null-link'", "input_token" to "NULL",
                ),
            )
            db.execSQL(
                "UPDATE index_directory_work SET execution_state = 'COMPLETED', " +
                    "terminal_outcome = 'COMPLETED', terminal_enumeration_id = enumeration_id, " +
                    "last_committed_page_index = 1, terminal_page_index = 1, reconciliation_eligible = 1 " +
                    "WHERE session_id = ? AND generation = ?",
                arrayOf(session.sessionId, session.generation.toString()),
            )
            db.execSQL(
                "UPDATE directory_index_states SET state = 'FULLY_SCANNED', " +
                    "enumeration_quality = 'COMPLETE_FLOW', last_page_index = 1, next_page_token = NULL " +
                    "WHERE session_id = ? AND generation = ?",
                arrayOf(session.sessionId, session.generation.toString()),
            )
        }
        database.writeImmediate { db ->
            (NexusDatabase.SCHEMA4_TRIGGER_STATEMENTS + NexusDatabase.SCHEMA5_TRIGGER_STATEMENTS +
                NexusDatabaseSchema6.round3TriggerStatements).forEach(db::execSQL)
        }
        val result = store.reconcileSession(
            CompleteIndexSessionRequest(session.sessionId, session.generation, write(session)),
        )
        assertFalse(result.reconciled)
        assertEquals(0, count("index_reconciliation_runs"))
        assertEquals(0, staleCount())
    }

    @Test
    fun round3OwnershipAndReplaceGuards() = runBlocking {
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
        store.reconcileSession(
            CompleteIndexSessionRequest(session.sessionId, session.generation, write(session)),
        )
        val completedFence = store.findSession(session.sessionId)!!.ownership!!.fencingToken
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db ->
                db.execSQL(
                    "UPDATE index_sessions SET state = 'RUNNING', owner_id = 'attacker', " +
                        "lease_expires_at_epoch_millis = 9999999999999 WHERE session_id = ?",
                    arrayOf(session.sessionId),
                )
            }
        }
        val completed = store.findSession(session.sessionId)!!
        assertEquals(IndexSessionState.COMPLETED, completed.state)
        assertEquals(completedFence, completed.ownership!!.fencingToken)
        assertEquals(null, completed.ownership!!.ownerId)

        val next = startSession()
        val beforeFence = next.ownership!!.fencingToken
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db ->
                db.execSQL(
                    "UPDATE index_sessions SET fencing_token = fencing_token - 1 WHERE session_id = ?",
                    arrayOf(next.sessionId),
                )
                db.execSQL(
                    "UPDATE index_source_runtime SET fencing_token = fencing_token - 1 " +
                        "WHERE provider_id = ? AND source_id = ?",
                    arrayOf(PROVIDER, SOURCE),
                )
            }
        }
        assertEquals(beforeFence, store.findSession(next.sessionId)!!.ownership!!.fencingToken)
        val claim = store.claimDirectory(claimRequest(next))
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db ->
                db.execSQL(
                    "UPDATE index_directory_work SET claim_owner_id = 'attacker', " +
                        "claim_fencing_token = claim_fencing_token + 1, " +
                        "claim_lease_expires_at_epoch_millis = 9999999999999 WHERE work_id = ?",
                    arrayOf(claim.workId),
                )
            }
        }
        assertEquals(claim.claimFencingToken, currentClaimWrite(next, root).claimFencingToken)

        store.commitPage(commit(next))
        val tables = listOf(
            "index_sessions", "index_source_runtime", "index_directory_work",
            "index_page_attempts", "index_page_commits",
        )
        val before = tables.associateWith(::count)
        for (setting in listOf("OFF", "ON")) {
            database.writeImmediate { db -> db.execSQL("PRAGMA recursive_triggers = $setting") }
            tables.forEach { table ->
                expectThrows(SQLiteException::class.java) {
                    database.writeImmediate { db ->
                        db.execSQL("INSERT OR REPLACE INTO $table SELECT * FROM $table LIMIT 1")
                    }
                }
            }
        }
        tables.forEach { table -> assertEquals(before.getValue(table), count(table)) }
    }

    @Test
    fun round3AcknowledgmentRequiresAccessibleSnapshot() = runBlocking {
        val session = startSession()
        database.writeImmediate { db ->
            db.execSQL(
                "INSERT INTO index_identity_conflicts (" +
                    "conflict_id, session_id, generation, provider_id, source_id, reason, state, " +
                    "created_at_epoch_millis) VALUES ('round3-access-conflict', ?, ?, ?, ?, " +
                    "'LOCATION_COLLISION', 'OPEN', 1)",
                arrayOf(session.sessionId, session.generation.toString(), PROVIDER, SOURCE),
            )
            insertAcknowledgmentProofDb(db, session, "round3-access-conflict", "round3-proof-1", 1)
        }
        database.writeImmediate { db -> insertAccessSnapshotDb(db, session, 2, "PERMISSION_REVOKED", false) }
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db ->
                db.execSQL(
                    "UPDATE index_identity_conflicts SET state = 'ACKNOWLEDGED', " +
                        "acknowledgment_proof_id = 'round3-proof-1' WHERE conflict_id = 'round3-access-conflict'",
                )
            }
        }
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db ->
                insertAcknowledgmentProofDb(db, session, "round3-access-conflict", "round3-proof-2", 2)
            }
        }
        assertEquals(
            "OPEN",
            database.read { db ->
                db.rawQuery(
                    "SELECT state FROM index_identity_conflicts WHERE conflict_id = 'round3-access-conflict'",
                    null,
                ).use { cursor -> check(cursor.moveToFirst()); cursor.getString(0) }
            },
        )
        assertEquals(1, count("index_conflict_acknowledgments"))
    }

    @Test
    fun round3UnscopedRootAndCoverageFailClosed() = runBlocking {
        val session = store.startSession(
            StartIndexSessionRequest(PROVIDER, SOURCE, rootDirectory = null),
        )
        val other = DirectoryIdentity.providerDirectory(PROVIDER, SOURCE, VOLUME, "late-root")
        expectThrows(SQLiteException::class.java) {
            database.writeImmediate { db ->
                db.insertOrThrow(
                    NexusDatabase.TABLE_INDEX_SESSION_ROOTS,
                    null,
                    ContentValues().apply {
                        put("session_id", session.sessionId)
                        put("generation", session.generation)
                        put("root_directory_key", other.directoryKey)
                        put("root_identity_kind", other.kind.name)
                        put("provider_directory_id", other.providerDirectoryId)
                        put("volume_id", other.volumeId)
                        put("requested_access_scope", session.accessScope.name)
                        put("authoritative_root_directory_key", other.directoryKey)
                        put("authoritative_root_identity_kind", other.kind.name)
                        put("authoritative_provider_directory_id", other.providerDirectoryId)
                        put("authoritative_volume_id", other.volumeId)
                        put("authoritative_access_scope", session.accessScope.name)
                        put("identity_schema_version", session.schemaVersions.identity)
                        put("directory_schema_version", session.schemaVersions.directory)
                        put("session_schema_version", session.schemaVersions.session)
                    },
                )
            }
        }
        assertEquals(0, count("index_session_roots"))
        val coverage = store.coverage(PROVIDER, SOURCE)
        assertFalse(coverage.sourceAccessible)
        assertFalse(coverage.scopedEnumerationComplete)
        assertEquals(com.nexus.core.models.UnvisitedAreaState.NOT_REQUESTED, coverage.unvisitedAreaState)
    }

    @Test
    fun round3CoverageRequiresCompleteFlowAndSnapshotGuarantee() = runBlocking {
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
        database.writeImmediate { db ->
            db.execSQL(
                "UPDATE directory_index_states SET enumeration_quality = 'INTERRUPTED' " +
                    "WHERE session_id = ? AND directory_key = ?",
                arrayOf(session.sessionId, root.directoryKey),
            )
        }
        var coverage = store.coverage(PROVIDER, SOURCE)
        assertEquals(0, coverage.directoriesEnumerated)
        assertFalse(coverage.scopedEnumerationComplete)
        database.writeImmediate { db ->
            db.execSQL(
                "UPDATE directory_index_states SET enumeration_quality = 'COMPLETE_FLOW' " +
                    "WHERE session_id = ? AND directory_key = ?",
                arrayOf(session.sessionId, root.directoryKey),
            )
            db.execSQL(
                "UPDATE index_directory_work SET consistency_class = 'OFFSET_UNVERIFIED' " +
                    "WHERE session_id = ? AND directory_key = ?",
                arrayOf(session.sessionId, root.directoryKey),
            )
        }
        coverage = store.coverage(PROVIDER, SOURCE)
        assertEquals(0, coverage.directoriesEnumerated)
        assertFalse(coverage.scopedEnumerationComplete)
    }

    @Test
    fun round3BusyBodyRetriesFromCleanTransaction() = runBlocking {
        val session = startSession()
        var attempts = 0
        database.writeImmediate { db ->
            attempts++
            if (attempts == 1) {
                db.execSQL(
                    "INSERT INTO index_identity_conflicts (" +
                        "conflict_id, session_id, generation, provider_id, source_id, reason, state, " +
                        "created_at_epoch_millis) VALUES ('busy-partial-row', ?, ?, ?, ?, " +
                        "'LOCATION_COLLISION', 'OPEN', 1)",
                    arrayOf(session.sessionId, session.generation.toString(), PROVIDER, SOURCE),
                )
                throw SQLiteException("database is locked")
            }
            db.execSQL(
                "INSERT INTO index_identity_conflicts (" +
                    "conflict_id, session_id, generation, provider_id, source_id, reason, state, " +
                    "created_at_epoch_millis) VALUES ('busy-retry-conflict', ?, ?, ?, ?, " +
                    "'LOCATION_COLLISION', 'OPEN', 1)",
                arrayOf(session.sessionId, session.generation.toString(), PROVIDER, SOURCE),
            )
        }
        assertEquals(2, attempts)
        assertEquals(0, countWhere("index_identity_conflicts", "conflict_id = 'busy-partial-row'"))
        assertEquals(1, countWhere("index_identity_conflicts", "conflict_id = 'busy-retry-conflict'"))
    }

    private fun insertAccessSnapshotDb(
        db: SQLiteDatabase,
        session: IndexSession,
        revision: Long,
        state: String,
        granted: Boolean,
    ) {
        db.execSQL(
            "INSERT INTO index_session_access_snapshots (" +
                "session_id, generation, access_revision, access_state, coverage_granted, " +
                "coverage_root_directory_key, coverage_requested_scope, created_at_epoch_millis) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, 1)",
            arrayOf(
                session.sessionId, session.generation.toString(), revision.toString(), state,
                if (granted) "1" else "0", root.directoryKey, session.accessScope.name,
            ),
        )
        db.execSQL(
            "UPDATE index_session_access SET access_revision = ? WHERE session_id = ? AND generation = ?",
            arrayOf(revision.toString(), session.sessionId, session.generation.toString()),
        )
    }

    private fun insertAcknowledgmentProofDb(
        db: SQLiteDatabase,
        session: IndexSession,
        conflictId: String,
        proofId: String,
        revision: Long,
    ) {
        val ownership = session.ownership!!
        db.execSQL(
            "INSERT INTO index_conflict_acknowledgments (" +
                "proof_id, conflict_id, session_id, generation, owner_id, session_fencing_token, " +
                "access_revision, proof_version, created_at_epoch_millis, evidence_state) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, 1, 1, 'VERIFIED')",
            arrayOf(
                proofId, conflictId, session.sessionId, session.generation.toString(), ownership.ownerId!!,
                ownership.fencingToken.toString(), revision.toString(),
            ),
        )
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
        nextPageToken: String? = null,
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
                nextPageToken = nextPageToken,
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
