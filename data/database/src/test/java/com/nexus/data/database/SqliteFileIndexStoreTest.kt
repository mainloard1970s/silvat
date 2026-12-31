package com.nexus.data.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.nexus.core.models.CoverageAccessScope
import com.nexus.core.models.DirectoryEnumerationQuality
import com.nexus.core.models.DirectoryIdentity
import com.nexus.core.models.DirectoryScanState
import com.nexus.core.models.FileCapabilities
import com.nexus.core.models.FileHandle
import com.nexus.core.models.FileIdentity
import com.nexus.core.models.FileLocation
import com.nexus.core.models.FileLocator
import com.nexus.core.models.IndexedFileLifecycleState
import com.nexus.core.models.IndexConflictReason
import com.nexus.core.models.IndexFailureReason
import com.nexus.core.models.IndexItemMetadata
import com.nexus.core.models.IndexObservation
import com.nexus.core.models.IndexSchemaVersions
import com.nexus.core.models.IndexSession
import com.nexus.core.models.IndexSessionState
import com.nexus.core.models.MetadataField
import com.nexus.core.models.StorageSourceAccessState
import com.nexus.core.models.StorageSourceDescriptor
import com.nexus.core.models.StorageSourceKind
import com.nexus.core.models.StorageUri
import com.nexus.core.storageapi.CancelIndexSessionRequest
import com.nexus.core.storageapi.ClaimDirectoryRequest
import com.nexus.core.storageapi.CompleteIndexSessionRequest
import com.nexus.core.storageapi.DirectoryCompletion
import com.nexus.core.storageapi.FileIndexException
import com.nexus.core.storageapi.FailIndexSessionRequest
import com.nexus.core.storageapi.IndexPageCommit
import com.nexus.core.storageapi.RegisterDirectoryRequest
import com.nexus.core.storageapi.ResumeIndexSessionRequest
import com.nexus.core.storageapi.StartIndexSessionRequest
import com.nexus.core.storageapi.IndexWriteOwnership
import com.nexus.core.storageapi.RefreshAccessSnapshotRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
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
class SqliteFileIndexStoreTest {
    private lateinit var context: Context
    private lateinit var database: NexusDatabase
    private lateinit var store: SqliteFileIndexStore
    private var nextId = 0

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(TEST_DATABASE)
        database = NexusDatabase(context, TEST_DATABASE)
        nextId = 0
        store = newStore()
    }

    @After
    fun tearDown() {
        runBlocking { database.close() }
        context.deleteDatabase(TEST_DATABASE)
    }

    @Test
    fun activeSessionIsUniqueAndOlderGenerationCannotWrite() = runBlocking {
        val first = startSession()
        assertEquals(1L, first.generation)
        assertThrows(FileIndexException.ActiveSessionExists::class.java) {
            runBlocking { store.startSession(startRequest()) }
        }

        store.cancelSession(CancelIndexSessionRequest(first.sessionId, first.generation).withOwnership(first))
        val second = startSession()
        assertEquals(2L, second.generation)
        assertNotEquals(first.sessionId, second.sessionId)

        val oldCommit = commit(second, first, observations = listOf(observation("old")))
        assertThrows(FileIndexException.StaleSession::class.java) {
            runBlocking { store.commitPage(oldCommit) }
        }

        val current = commit(second, second, observations = listOf(observation("current")))
        store.commitPage(current)
        val files = database.read { db ->
            db.rawQuery("SELECT display_name FROM indexed_files", null).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(cursor.getString(0))
                }
            }
        }
        assertEquals(listOf("name-current"), files)
    }

    @Test
    fun pageCommitChecksInputTokenAndReplayIsIdempotent() = runBlocking {
        val session = startSession()
        val firstObservation = observation("one")
        val firstCommit = commit(
            session = session,
            sessionForGeneration = session,
            observations = listOf(firstObservation),
            nextPageToken = "next-token",
        )
        store.commitPage(firstCommit)

        val wrongToken = commit(
            session = session,
            sessionForGeneration = session,
            observations = listOf(observation("two")),
            pageIndex = 1,
            pageToken = "wrong-token",
            commitId = "wrong-token-commit",
        )
        assertThrows(FileIndexException.IncompatibleResume::class.java) {
            runBlocking { store.commitPage(wrongToken) }
        }
        assertEquals(1, count("index_observations"))

        val secondCommit = commit(
            session = session,
            sessionForGeneration = session,
            observations = listOf(observation("two")),
            pageIndex = 1,
            pageToken = "next-token",
            commitId = "second-commit",
        )
        val firstResult = store.commitPage(secondCommit)
        val replay = store.commitPage(secondCommit.copy(ownership = firstResult.ownership))

        assertEquals(firstResult.inserted, replay.inserted)
        assertEquals(firstResult.updated, replay.updated)
        assertEquals(firstResult.conflicts, replay.conflicts)
        assertEquals(2, count("index_observations"))
        assertEquals(2, count("indexed_files"))
    }

    @Test
    fun rawUriIsNotPersistedAndUnknownIdentityIsNotMerged() = runBlocking {
        val session = startSession()
        val first = observation(
            id = "unknown-one",
            documentId = null,
            uri = "content://provider/private/first-name",
        )
        val second = observation(
            id = "unknown-two",
            documentId = null,
            uri = "content://provider/private/first-name",
        )
        store.commitPage(commit(session, session, observations = listOf(first, second)))

        assertEquals(2, count("indexed_files"))
        database.read { db ->
            val columns = db.rawQuery("PRAGMA table_info(indexed_files)", null).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(cursor.getString(1))
                }
            }
            assertFalse(columns.contains("uri"))
            assertFalse(columns.contains("current_uri"))
            val rawUriRows = db.rawQuery(
                "SELECT COUNT(*) FROM indexed_files WHERE " +
                    "locator_provider_document_id LIKE '%content://%' OR " +
                    "locator_opaque_value LIKE '%content://%'",
                null,
            ).use { cursor ->
                cursor.moveToFirst()
                cursor.getInt(0)
            }
            assertEquals(0, rawUriRows)
        }
        val files = database.read { db ->
            db.rawQuery("SELECT record_id FROM indexed_files", null).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(cursor.getString(0))
                }
            }
        }
        files.forEach { recordId ->
            val file = store.findIndexedFile(recordId)!!
            assertNull(file.currentLocation?.uri)
            assertNull(file.identity.providerIdentityKey)
        }
    }

    @Test
    fun identityCollisionIsPreservedAsConflict() = runBlocking {
        val session = startSession()
        val original = observation("original", documentId = "document-one")
        store.commitPage(
            commit(session, session, observations = listOf(original), nextPageToken = "next"),
        )
        val conflicting = observation(
            id = "conflicting",
            documentId = "document-two",
            locatorDocumentId = "document-one",
        )
        val result = store.commitPage(
            commit(
                session = session,
                sessionForGeneration = session,
                observations = listOf(conflicting),
                pageIndex = 1,
                pageToken = "next",
                commitId = "conflict-commit",
            ),
        )

        assertEquals(1, result.conflicts)
        assertEquals(1, count("index_identity_conflicts"))
        assertEquals(1, count("indexed_files"))
        val conflicts = store.identityConflicts(PROVIDER, SOURCE)
        assertEquals(1, conflicts.size)
        assertEquals(IndexConflictReason.LOCATION_COLLISION, conflicts.single().reason)
        assertNull(conflicts.single().incomingLocation?.uri)
        val originalFile = database.read { db ->
            db.rawQuery("SELECT provider_document_id FROM indexed_files", null).use { cursor ->
                cursor.moveToFirst()
                cursor.getString(0)
            }
        }
        assertEquals("document-one", originalFile)
    }

    @Test
    fun incompleteSessionDoesNotReconcileAndCompleteSessionOnlyMarksStale() = runBlocking {
        val first = startSession()
        store.commitPage(commit(first, first, observations = listOf(observation("file"))))
        store.completeDirectory(
            DirectoryCompletion(
                sessionId = first.sessionId,
                generation = first.generation,
                directory = root,
                pageIndex = 0,
                enumerationQuality = DirectoryEnumerationQuality.COMPLETE_FLOW,
                consistencyClass = "SNAPSHOT_GUARANTEED",
                reconciliationEligible = true,
            ).withOwnership(first),
        )
        store.completeSession(CompleteIndexSessionRequest(first.sessionId, first.generation).withOwnership(first))

        val interrupted = startSession()
        store.commitPage(commit(interrupted, interrupted, observations = emptyList()))
        store.completeDirectory(
            DirectoryCompletion(
                sessionId = interrupted.sessionId,
                generation = interrupted.generation,
                directory = root,
                pageIndex = 0,
                enumerationQuality = DirectoryEnumerationQuality.INTERRUPTED,
            ).withOwnership(interrupted),
        )
        val partial = store.completeSession(
            CompleteIndexSessionRequest(interrupted.sessionId, interrupted.generation).withOwnership(interrupted),
        )
        assertFalse(partial.reconciled)
        assertEquals(0, staleCount())

        val complete = startSession()
        store.commitPage(commit(complete, complete, observations = emptyList()))
        store.completeDirectory(
            DirectoryCompletion(
                sessionId = complete.sessionId,
                generation = complete.generation,
                directory = root,
                pageIndex = 0,
                enumerationQuality = DirectoryEnumerationQuality.COMPLETE_FLOW,
                consistencyClass = "SNAPSHOT_GUARANTEED",
                reconciliationEligible = true,
            ).withOwnership(complete),
        )
        val finished = store.completeSession(
            CompleteIndexSessionRequest(complete.sessionId, complete.generation).withOwnership(complete),
        )
        assertTrue(finished.reconciled)
        assertEquals(1, finished.staleCandidates)
        assertEquals(1, staleCount())
        assertEquals(0, countWhere("indexed_files", "lifecycle_state = 'DELETED_CONFIRMED'"))
    }

    @Test
    fun folderOnlyScanRejectsSiblingAndProtectsCurrentSessionObservations() = runBlocking {
        val first = startSession()
        store.commitPage(
            commit(
                first,
                first,
                observations = listOf(observation("move")),
                nextPageToken = "first-next",
            ),
        )
        store.cancelSession(CancelIndexSessionRequest(first.sessionId, first.generation).withOwnership(first))

        val second = startSession()
        val otherDirectory = DirectoryIdentity.providerDirectory(
            providerId = PROVIDER,
            sourceId = SOURCE,
            volumeId = VOLUME,
            providerDirectoryId = "other-directory",
        )
        assertThrows(FileIndexException.InvalidDirectoryIdentity::class.java) {
            runBlocking {
                store.registerDirectory(
                    RegisterDirectoryRequest(second.sessionId, second.generation, otherDirectory).withOwnership(second),
                )
            }
        }
        val moved = observation(
            id = "move-second",
            documentId = "document-move",
            parent = root,
        )
        store.commitPage(
            commit(
                session = second,
                sessionForGeneration = second,
                observations = listOf(moved),
                nextPageToken = "second-next",
                commitId = "move-commit",
            ),
        )
        store.commitPage(
            commit(
                session = second,
                sessionForGeneration = second,
                observations = emptyList(),
                pageIndex = 1,
                pageToken = "second-next",
                commitId = "root-empty-commit",
            ),
        )
        store.completeDirectory(
            DirectoryCompletion(
                sessionId = second.sessionId,
                generation = second.generation,
                directory = root,
                pageIndex = 1,
                enumerationQuality = DirectoryEnumerationQuality.COMPLETE_FLOW,
                consistencyClass = "SNAPSHOT_GUARANTEED",
                reconciliationEligible = true,
            ).withOwnership(second),
        )
        val result = store.completeSession(
            CompleteIndexSessionRequest(second.sessionId, second.generation).withOwnership(second),
        )

        assertTrue(result.reconciled)
        assertEquals(0, result.staleCandidates)
        val recordId = database.read { db ->
            db.rawQuery("SELECT record_id FROM indexed_files", null).use { cursor ->
                cursor.moveToFirst()
                cursor.getString(0)
            }
        }
        assertEquals(
            IndexedFileLifecycleState.CURRENT,
            store.findIndexedFile(recordId)!!.lifecycleState,
        )
    }

    @Test
    fun coverageRetainsSelectedScopeAndMetadataCompleteness() = runBlocking {
        val session = startSession(accessScope = CoverageAccessScope.SELECTED)
        val incomplete = observation("incomplete").copy(
            metadata = observation("incomplete").metadata.copy(
                unknownMetadataFields = setOf(MetadataField.SIZE),
            ),
        )
        store.commitPage(commit(session, session, observations = listOf(incomplete)))
        val before = store.coverage(PROVIDER, SOURCE)
        assertEquals(CoverageAccessScope.SELECTED, before.accessScope)
        assertTrue(before.partiallyAccessible)
        assertEquals(1, before.itemsObserved)
        assertEquals(1, before.uniqueItemsIndexed)
        assertEquals(1, before.itemsWithIncompleteMetadata)
        assertFalse(before.scopedEnumerationComplete)

        store.completeDirectory(
            DirectoryCompletion(
                sessionId = session.sessionId,
                generation = session.generation,
                directory = root,
                pageIndex = 0,
                enumerationQuality = DirectoryEnumerationQuality.COMPLETE_FLOW,
                consistencyClass = "SNAPSHOT_GUARANTEED",
                reconciliationEligible = true,
            ).withOwnership(session),
        )
        store.completeSession(CompleteIndexSessionRequest(session.sessionId, session.generation).withOwnership(session))
        val after = store.coverage(PROVIDER, SOURCE)
        assertEquals(CoverageAccessScope.SELECTED, after.accessScope)
        assertTrue(after.partiallyAccessible)
        assertTrue(after.scopedEnumerationComplete)
    }

    @Test
    fun processRecreationPreservesSessionHistoryAndResume() = runBlocking {
        val session = startSession()
        store.commitPage(
            commit(
                session = session,
                sessionForGeneration = session,
                observations = listOf(observation("persisted")),
                nextPageToken = "resume-token",
            ),
        )
        val cancelled = store.cancelSession(
            CancelIndexSessionRequest(session.sessionId, session.generation).withOwnership(session),
        )
        database.close()
        database = NexusDatabase(context, TEST_DATABASE)
        store = newStore()

        val resumed = store.resumeSession(
            ResumeIndexSessionRequest(session.sessionId, expectedOwnership = cancelled.ownership),
        )
        assertEquals(session.sessionId, resumed.sessionId)
        assertEquals(session.generation, resumed.generation)
        assertEquals(1, count("index_sessions"))
        assertEquals(1, count("index_observations"))
        assertEquals("resume-token", resumed.resumeState?.pageToken)
    }

    @Test
    fun cancellationIsNotWrappedAndTransactionRollsBack() = runBlocking {
        val cancellation = CancellationException("stop")
        val cancellingStore = SqliteFileIndexStore(
            database,
            clock = { throw cancellation },
            idGenerator = { "id-${++nextId}" },
        )

        val thrown = assertThrows(CancellationException::class.java) {
            runBlocking { cancellingStore.startSession(startRequest()) }
        }
        assertEquals("stop", thrown.message)
        assertEquals(0, count("index_sessions"))
    }

    @Test
    fun mutationDuringPaginationRequiresRevalidationWithoutReconciliation() = runBlocking {
        val first = startSession()
        store.commitPage(commit(first, first, observations = listOf(observation("file"))))
        store.completeDirectory(
            DirectoryCompletion(
                sessionId = first.sessionId,
                generation = first.generation,
                directory = root,
                pageIndex = 0,
                enumerationQuality = DirectoryEnumerationQuality.COMPLETE_FLOW,
                consistencyClass = "SNAPSHOT_GUARANTEED",
                reconciliationEligible = true,
            ).withOwnership(first),
        )
        store.completeSession(CompleteIndexSessionRequest(first.sessionId, first.generation).withOwnership(first))

        val second = startSession()
        store.commitPage(commit(second, second, observations = emptyList()))
        store.completeDirectory(
            DirectoryCompletion(
                sessionId = second.sessionId,
                generation = second.generation,
                directory = root,
                pageIndex = 0,
                enumerationQuality = DirectoryEnumerationQuality.COMPLETE_FLOW,
                consistencyClass = "SNAPSHOT_GUARANTEED",
                reconciliationEligible = true,
                mutationObserved = true,
            ).withOwnership(second),
        )
        val result = store.completeSession(
            CompleteIndexSessionRequest(second.sessionId, second.generation).withOwnership(second),
        )

        assertFalse(result.reconciled)
        assertEquals(DirectoryScanState.NEEDS_REVALIDATION, store.findDirectoryState(
            PROVIDER,
            SOURCE,
            root.directoryKey!!,
        )!!.state)
        assertEquals(0, staleCount())
    }

    @Test
    fun resumeRejectsWrongDirectoryTokenVersionAndSchema() = runBlocking {
        val session = startSession()
        val committed = store.commitPage(
            commit(
                session = session,
                sessionForGeneration = session,
                observations = listOf(observation("resume")),
                nextPageToken = "next-token",
            ),
        )
        val resume = committed.session.resumeState!!
        val cancelled = store.cancelSession(
            CancelIndexSessionRequest(session.sessionId, session.generation).withOwnership(session),
        )
        val otherDirectory = DirectoryIdentity.providerDirectory(
            providerId = PROVIDER,
            sourceId = SOURCE,
            volumeId = VOLUME,
            providerDirectoryId = "other",
        )

        assertThrows(FileIndexException.IncompatibleResume::class.java) {
            runBlocking {
                store.resumeSession(
                    ResumeIndexSessionRequest(session.sessionId, expectedOwnership = cancelled.ownership, resumeState = resume.copy(directory = otherDirectory)),
                )
            }
        }
        assertThrows(FileIndexException.IncompatibleResume::class.java) {
            runBlocking {
                store.resumeSession(
                    ResumeIndexSessionRequest(session.sessionId, expectedOwnership = cancelled.ownership, resumeState = resume.copy(tokenVersion = 2)),
                )
            }
        }
        assertThrows(FileIndexException.IncompatibleResume::class.java) {
            runBlocking {
                store.resumeSession(
                    ResumeIndexSessionRequest(
                        session.sessionId,
                        expectedOwnership = cancelled.ownership,
                        resumeState = resume.copy(schemaVersions = resume.schemaVersions.copy(identity = 99)),
                    ),
                )
            }
        }

        val resumed = store.resumeSession(
            ResumeIndexSessionRequest(session.sessionId, expectedOwnership = cancelled.ownership, resumeState = resume),
        )
        assertEquals(session.generation, resumed.generation)
        assertEquals(1, count("index_sessions"))
    }

    @Test
    fun duplicateObservationWithChangedMetadataBecomesConflict() = runBlocking {
        val session = startSession()
        val original = observation("duplicate")
        store.commitPage(
            commit(session, session, observations = listOf(original), nextPageToken = "next"),
        )
        val changed = original.copy(
            metadata = original.metadata.copy(displayName = "changed-name"),
        )
        val result = store.commitPage(
            commit(
                session = session,
                sessionForGeneration = session,
                observations = listOf(changed),
                pageIndex = 1,
                pageToken = "next",
                commitId = "changed-duplicate",
            ),
        )

        assertEquals(1, result.conflicts)
        assertEquals(1, count("index_identity_conflicts"))
        val recordId = database.read { db ->
            db.rawQuery("SELECT record_id FROM indexed_files", null).use { cursor ->
                cursor.moveToFirst()
                cursor.getString(0)
            }
        }
        assertEquals("name-duplicate", store.findIndexedFile(recordId)!!.metadata.displayName)
    }

    @Test
    fun removingSourceDescriptorPreservesIndexedFiles() = runBlocking {
        val session = startSession()
        store.commitPage(commit(session, session, observations = listOf(observation("keep"))))
        val descriptors = SqliteStorageSourceDescriptorStore(database)
        descriptors.upsert(
            StorageSourceDescriptor(
                sourceId = SOURCE,
                providerId = PROVIDER,
                kind = StorageSourceKind.COLLECTION,
                category = "IMAGES",
                volumeId = VOLUME,
                lastAccessState = StorageSourceAccessState.ACCESSIBLE,
            ),
        )

        assertTrue(descriptors.delete(PROVIDER, SOURCE))
        assertEquals(1, count("indexed_files"))
    }

    @Test
    fun unsupportedIdentitySchemaIsRejectedWithoutWriting() = runBlocking {
        val request = startRequest().copy(
            schemaVersions = IndexSchemaVersions(identity = 99),
        )

        assertThrows(FileIndexException.InvalidState::class.java) {
            runBlocking { store.startSession(request) }
        }
        assertEquals(0, count("index_sessions"))
    }

    @Test
    fun completedSessionRequiresNewGenerationAndPermissionResumeRequiresRevalidation() = runBlocking {
        val first = startSession()
        store.commitPage(commit(first, first, observations = emptyList()))
        store.completeDirectory(
            DirectoryCompletion(
                sessionId = first.sessionId,
                generation = first.generation,
                directory = root,
                pageIndex = 0,
                enumerationQuality = DirectoryEnumerationQuality.COMPLETE_FLOW,
                consistencyClass = "SNAPSHOT_GUARANTEED",
                reconciliationEligible = true,
            ).withOwnership(first),
        )
        store.completeSession(CompleteIndexSessionRequest(first.sessionId, first.generation).withOwnership(first))

        assertThrows(FileIndexException.InvalidState::class.java) {
            runBlocking { store.resumeSession(ResumeIndexSessionRequest(first.sessionId)) }
        }
        val second = startSession()
        assertEquals(2L, second.generation)
        assertEquals(2, count("index_sessions"))
        store.commitPage(
            commit(
                session = second,
                sessionForGeneration = second,
                observations = emptyList(),
                nextPageToken = "next-token",
            ),
        )

        val failed = store.failSession(
            com.nexus.core.storageapi.FailIndexSessionRequest(
                sessionId = second.sessionId,
                generation = second.generation,
                reason = IndexFailureReason.PERMISSION_REVOKED,
            ).withOwnership(second),
        )
        assertThrows(FileIndexException.IncompatibleResume::class.java) {
            runBlocking {
                store.resumeSession(
                    ResumeIndexSessionRequest(second.sessionId, expectedOwnership = failed.ownership),
                )
            }
        }
        val resumed = store.resumeSession(
            ResumeIndexSessionRequest(
                second.sessionId,
                accessRevalidated = true,
                expectedOwnership = failed.ownership,
            ),
        )
        assertEquals(IndexSessionState.RUNNING, resumed.state)
    }

    @Test
    fun forgedCompletedMarkerDoesNotBypassReplayValidation() = runBlocking {
        val session = startSession()
        store.commitPage(commit(session, session, observations = emptyList()))
        store.completeDirectory(
            DirectoryCompletion(
                sessionId = session.sessionId,
                generation = session.generation,
                directory = root,
                pageIndex = 0,
                enumerationQuality = DirectoryEnumerationQuality.INTERRUPTED,
            ).withOwnership(session),
        )
        store.completeSession(
            CompleteIndexSessionRequest(session.sessionId, session.generation).withOwnership(session),
        )
        database.writeImmediate { db ->
            db.execSQL(
                "UPDATE index_sessions SET state = 'COMPLETED', reconciliation_result = 'COMPLETED' " +
                    "WHERE session_id = ?",
                arrayOf(session.sessionId),
            )
        }
        val result = store.completeSession(
            CompleteIndexSessionRequest(session.sessionId, session.generation).withOwnership(session),
        )
        assertFalse(result.reconciled)
        assertEquals(0, staleCount())
    }

    @Test
    fun emptyRootSessionCannotReconcileWithoutScopeEvidence() = runBlocking {
        val session = store.startSession(startRequest().copy(rootDirectory = null))
        val result = store.completeSession(
            CompleteIndexSessionRequest(session.sessionId, session.generation).withOwnership(session),
        )
        assertFalse(result.reconciled)
        assertEquals(IndexSessionState.PARTIALLY_COMPLETED, result.session.state)
        assertEquals(0, staleCount())
    }

    @Test
    fun offsetUnverifiedEnumerationCannotReconcile() = runBlocking {
        val session = startSession()
        store.commitPage(commit(session, session, observations = emptyList()))
        store.completeDirectory(
            DirectoryCompletion(
                sessionId = session.sessionId,
                generation = session.generation,
                directory = root,
                pageIndex = 0,
                enumerationQuality = DirectoryEnumerationQuality.COMPLETE_FLOW,
            ).withOwnership(session),
        )
        val result = store.completeSession(
            CompleteIndexSessionRequest(session.sessionId, session.generation).withOwnership(session),
        )
        assertFalse(result.reconciled)
        assertEquals(0, staleCount())
    }

    private fun IndexSession.writeOwnership(): IndexWriteOwnership {
        val current = ownership!!
        return IndexWriteOwnership(
            sessionFencingToken = current.fencingToken,
            ownerId = current.ownerId!!,
        )
    }

    private fun currentClaimWrite(session: IndexSession, directory: DirectoryIdentity): IndexWriteOwnership {
        val base = session.writeOwnership()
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

    private fun completionWrite(session: IndexSession, directory: DirectoryIdentity): IndexWriteOwnership {
        val current = currentClaimWrite(session, directory)
        if (current.claimFencingToken != null) return current
        val claim = runBlocking {
            store.claimDirectory(
                ClaimDirectoryRequest(
                    sessionId = session.sessionId,
                    generation = session.generation,
                    directory = directory,
                    ownership = session.writeOwnership(),
                ),
            )
        }
        return session.writeOwnership().copy(
            claimFencingToken = claim.claimFencingToken,
            accessRevision = claim.accessRevision,
        )
    }

    private fun initialAccess(session: IndexSession) = RefreshAccessSnapshotRequest(
        sessionId = session.sessionId,
        expectedOwnership = session.ownership!!,
        accessState = StorageSourceAccessState.ACCESSIBLE,
        coverageGranted = true,
        coverageRootDirectoryKey = session.currentDirectoryKey,
        coverageRequestedScope = session.accessScope,
    )

    private fun RegisterDirectoryRequest.withOwnership(session: IndexSession) =
        copy(ownership = session.writeOwnership())

    private fun DirectoryCompletion.withOwnership(session: IndexSession) =
        copy(ownership = completionWrite(session, directory))

    private fun CompleteIndexSessionRequest.withOwnership(session: IndexSession) =
        copy(ownership = session.writeOwnership())

    private fun CancelIndexSessionRequest.withOwnership(session: IndexSession) =
        copy(ownership = session.writeOwnership())

    private fun FailIndexSessionRequest.withOwnership(session: IndexSession) =
        copy(ownership = session.writeOwnership())

    private fun newStore() = SqliteFileIndexStore(
        database,
        clock = { 1_000L },
        idGenerator = { "id-${++nextId}" },
    )

    private val root = DirectoryIdentity.sourceRoot(PROVIDER, SOURCE, VOLUME)

    private fun startRequest(
        accessScope: CoverageAccessScope = CoverageAccessScope.UNKNOWN,
    ) = StartIndexSessionRequest(
        providerId = PROVIDER,
        sourceId = SOURCE,
        accessScope = accessScope,
        rootDirectory = root,
    )

    private fun startSession(
        accessScope: CoverageAccessScope = CoverageAccessScope.UNKNOWN,
    ): IndexSession {
        val session = runBlocking { store.startSession(startRequest(accessScope)) }
        return runBlocking { store.bootstrapAccessSnapshotForTest(initialAccess(session)) }
    }

    private fun observation(
        id: String,
        documentId: String? = "document-$id",
        uri: String = "content://provider/private/$id",
        parent: DirectoryIdentity = root,
        locatorDocumentId: String? = documentId,
    ): IndexObservation {
        val identity = if (documentId == null) {
            FileIdentity.locationOnly(PROVIDER, SOURCE, VOLUME)
        } else {
            FileIdentity.providerDocument(PROVIDER, SOURCE, VOLUME, documentId)
        }
        val handle = FileHandle(
            sourceId = SOURCE,
            uri = StorageUri(uri),
            providerId = PROVIDER,
            documentId = documentId,
            volumeId = VOLUME,
            isDirectory = false,
        )
        val location = if (locatorDocumentId == null) {
            FileLocation.fromHandle(handle, 1_000L)
        } else {
            FileLocation(
                providerId = PROVIDER,
                sourceId = SOURCE,
                volumeId = VOLUME,
                uri = handle.uri,
                locator = FileLocator.providerDocument(locatorDocumentId),
                observedAtEpochMillis = 1_000L,
            )
        }
        return IndexObservation(
            observationId = id,
            identity = identity,
            location = location,
            parentDirectory = parent,
            metadata = IndexItemMetadata(
                displayName = "name-$id",
                mimeType = "text/plain",
                sizeBytes = 1L,
                lastModifiedEpochMillis = 1_000L,
                createdEpochMillis = 1_000L,
                isDirectory = false,
                capabilities = FileCapabilities(),
            ),
            rowIndex = id.hashCode().let { if (it < 0) -it else it },
            observedAtEpochMillis = 1_000L,
        )
    }

    private fun commit(
        session: com.nexus.core.models.IndexSession,
        sessionForGeneration: com.nexus.core.models.IndexSession,
        directory: DirectoryIdentity = root,
        observations: List<IndexObservation>,
        pageIndex: Int = 0,
        pageToken: String? = null,
        nextPageToken: String? = null,
        commitId: String = "commit-${++nextId}",
    ) = IndexPageCommit(
        commitId = commitId,
        sessionId = sessionForGeneration.sessionId,
        generation = sessionForGeneration.generation,
        directory = directory,
        pageIndex = pageIndex,
        observations = observations,
        pageToken = pageToken,
        nextPageToken = nextPageToken,
        tokenVersion = 1,
        ownership = currentClaimWrite(sessionForGeneration, directory),
    )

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
        const val TEST_DATABASE = "nexus-file-index-store-test.db"
        const val PROVIDER = "media-store"
        const val SOURCE = "source"
        const val VOLUME = "volume"
    }
}
