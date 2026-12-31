package com.nexus.data.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import com.nexus.core.models.DirectoryIdentity
import com.nexus.core.storageapi.CompleteIndexSessionRequest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NexusDatabaseSchema5RemediationMigrationTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(TEST_DATABASE)
    }

    @After
    fun tearDown() {
        context.deleteDatabase(TEST_DATABASE)
    }

    @Test
    fun populatedSchemaFourEvidenceRemainsHistoricalAndCannotReconcile() = runBlocking {
        createSchema4Database(pointerRevision = 1L, populated = true)
        val database = NexusDatabase(context, TEST_DATABASE)
        database.read { db ->
            assertEquals(6, db.version)
            assertEquals(
                "LEGACY_UNVERIFIED",
                db.rawQuery(
                    "SELECT reconciliation_result FROM index_sessions WHERE session_id = 'legacy-session'",
                    null,
                ).use { cursor ->
                    check(cursor.moveToFirst())
                    cursor.getString(0)
                },
            )
            assertEquals(
                "COMPLETED",
                db.rawQuery(
                    "SELECT legacy_reconciliation_result FROM index_sessions WHERE session_id = 'legacy-session'",
                    null,
                ).use { cursor ->
                    check(cursor.moveToFirst())
                    cursor.getString(0)
                },
            )
            assertEquals(1, count(db, "index_directory_work", "reconciliation_eligible = 0"))
            assertEquals(1, count(db, "indexed_files", null))
            assertEquals(2, count(db, "index_page_attempts", null))
            assertEquals(1, count(db, "index_page_commits", null))
            assertEquals(1, count(db, "index_directory_discoveries", null))
            assertEquals(1, count(db, "index_identity_conflicts", null))
            assertEquals(1, count(db, "index_session_access_snapshots", null))
        }
        val result = SqliteFileIndexStore(database).completeSession(
            CompleteIndexSessionRequest("legacy-session", 1L),
        )
        assertFalse(result.reconciled)
        val pointerError = runCatching {
            database.writeImmediate { db ->
                db.execSQL(
                    "UPDATE index_session_access SET access_revision = 1 WHERE session_id = 'legacy-session'",
                )
            }
        }.exceptionOrNull()
        assertTrue(pointerError is SQLiteException)
        runBlocking { database.close() }
    }

    @Test
    fun malformedLegacyAccessPointerAbortsWholeMigration() {
        createSchema4Database(pointerRevision = 2L, populated = false)
        val error = runCatching {
            val database = NexusDatabase(context, TEST_DATABASE)
            runBlocking {
                database.read { db -> db.rawQuery("SELECT 1", null).close() }
                database.close()
            }
        }.exceptionOrNull()
        assertTrue(error is SQLiteException)
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(TEST_DATABASE), null).use { db ->
            assertEquals(4, db.version)
            assertFalse(hasColumn(db, "index_sessions", "reconciliation_proof_id"))
        }
    }

    @Test
    fun duplicateLegacyCommittedCoordinatesAbortWholeMigration() {
        createSchema4Database(pointerRevision = 1L, populated = true)
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(TEST_DATABASE), null).use { db ->
            db.execSQL("DROP INDEX index_page_attempts_committed_coordinates")
            db.execSQL("DROP TRIGGER index_page_attempts_insert_conflict_guard")
            db.execSQL(
                "INSERT INTO index_page_attempts (" +
                    "attempt_id, session_id, generation, work_id, directory_key, enumeration_id, " +
                    "page_index, input_token, input_token_version, page_size, state, " +
                    "session_fencing_token, claim_fencing_token, access_revision, payload_hash, " +
                    "canonical_serialization_version, created_at_epoch_millis, updated_at_epoch_millis) " +
                    "SELECT 'attempt-v1-duplicate', session_id, generation, work_id, directory_key, " +
                    "enumeration_id, page_index, input_token, input_token_version, page_size, state, " +
                    "session_fencing_token, claim_fencing_token, access_revision, payload_hash, " +
                    "canonical_serialization_version, created_at_epoch_millis, updated_at_epoch_millis " +
                    "FROM index_page_attempts WHERE attempt_id = 'attempt-v1'",
            )
        }
        val error = runCatching {
            val database = NexusDatabase(context, TEST_DATABASE)
            runBlocking {
                database.read { db -> db.rawQuery("SELECT 1", null).close() }
                database.close()
            }
        }.exceptionOrNull()
        assertTrue(error is SQLiteException)
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(TEST_DATABASE), null).use { db ->
            assertEquals(4, db.version)
            assertFalse(hasColumn(db, "index_sessions", "reconciliation_proof_id"))
            assertEquals(2, count(db, "index_page_attempts", "state = 'COMMITTED'"))
        }
    }

    @Test
    fun existingVersionFiveDatabaseReceivesRoundTwoGuards() = runBlocking {
        createSchema4Database(pointerRevision = 1L, populated = false)
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(TEST_DATABASE), null).use { db ->
            db.setVersion(5)
        }
        val database = NexusDatabase(context, TEST_DATABASE)
        database.read { db ->
            assertEquals(6, db.version)
            assertTrue(hasColumn(db, "index_sessions", "reconciliation_proof_id"))
            assertTrue(
                db.rawQuery(
                    "SELECT 1 FROM sqlite_master WHERE type = 'trigger' " +
                        "AND name = 'indexed_files_stale_insert_guard'",
                    null,
                ).use { cursor -> cursor.moveToFirst() },
            )
        }
        runBlocking { database.close() }
    }

    @Test
    fun schema6UpgradeRepairsMissingAndIncorrectObjects() = runBlocking {
        createSchema4Database(pointerRevision = 1L, populated = false)
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(TEST_DATABASE), null).use { db ->
            db.execSQL("DROP INDEX index_page_attempts_committed_coordinates")
            db.execSQL("DROP TRIGGER index_sessions_identity_immutable")
            db.execSQL(
                "CREATE TRIGGER index_sessions_identity_immutable BEFORE UPDATE ON index_sessions " +
                    "WHEN 0 BEGIN SELECT 1; END",
            )
            db.execSQL(
                "CREATE VIEW index_reconciliation_eligibility_round2 AS " +
                    "SELECT 1 AS session_id, 1 AS generation",
            )
            db.setVersion(5)
        }
        val database = NexusDatabase(context, TEST_DATABASE)
        database.read { db ->
            assertEquals(6, db.version)
            assertTrue(
                db.rawQuery(
                    "SELECT 1 FROM sqlite_master WHERE type = 'index' " +
                        "AND name = 'index_page_attempts_committed_coordinates'",
                    null,
                ).use { cursor -> cursor.moveToFirst() },
            )
            assertEquals(
                0,
                db.rawQuery("SELECT COUNT(*) FROM index_reconciliation_eligibility_round2", null).use { cursor ->
                    check(cursor.moveToFirst())
                    cursor.getInt(0)
                },
            )
        }
        val identityError = runCatching {
            database.writeImmediate { db ->
                db.execSQL("UPDATE index_sessions SET provider_id = 'changed' WHERE session_id = 'legacy-session'")
            }
        }.exceptionOrNull()
        assertTrue(identityError is SQLiteException)
        runBlocking { database.close() }
    }

    @Test
    fun partiallyAppliedSchema6ColumnIsRejectedWithoutAdvancingVersion() {
        createSchema4Database(pointerRevision = 1L, populated = false)
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(TEST_DATABASE), null).use { db ->
            db.execSQL("ALTER TABLE index_sessions ADD COLUMN scope_initialization TEXT")
            db.setVersion(5)
        }
        val error = runCatching {
            val database = NexusDatabase(context, TEST_DATABASE)
            runBlocking { database.read { } }
        }.exceptionOrNull()
        assertTrue(error is SQLiteException)
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(TEST_DATABASE), null).use { db ->
            assertEquals(5, db.version)
            assertFalse(hasColumn(db, "index_reconciliation_runs", "evidence_state"))
        }
    }

    @Test
    fun inconsistentSchema5OwnershipRollsBackWholeUpgrade() {
        createSchema4Database(pointerRevision = 1L, populated = false)
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(TEST_DATABASE), null).use { db ->
            db.execSQL(
                "UPDATE index_source_runtime SET active_session_id = 'missing-session' " +
                    "WHERE provider_id = 'media-store' AND source_id = 'source'",
            )
            db.setVersion(5)
        }
        val error = runCatching {
            val database = NexusDatabase(context, TEST_DATABASE)
            runBlocking { database.read { } }
        }.exceptionOrNull()
        assertTrue(error is SQLiteException)
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(TEST_DATABASE), null).use { db ->
            assertEquals(5, db.version)
            assertFalse(hasColumn(db, "index_sessions", "scope_initialization"))
        }
    }

    @Test
    fun populatedLegacyProofIsPreservedButCannotAuthorizeReplay() = runBlocking {
        createSchema4Database(pointerRevision = 1L, populated = true)
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(TEST_DATABASE), null).use { db ->
            NexusDatabase.SCHEMA5_DDL_STATEMENTS.forEach(db::execSQL)
            db.execSQL(
                "INSERT INTO index_reconciliation_runs (" +
                    "proof_id, session_id, generation, proof_version, original_session_fencing_token, " +
                    "original_owner_id, terminal_session_fencing_token, terminal_runtime_fencing_token, " +
                    "access_revision, root_directory_key, requested_scope, result, created_at_epoch_millis) " +
                    "VALUES ('legacy-proof', 'legacy-session', 1, 1, 1, 'legacy-owner', 3, 3, 1, ?, " +
                    "'UNKNOWN', 'COMPLETED', 1)",
                arrayOf(root.directoryKey),
            )
            db.execSQL(
                "UPDATE index_sessions SET reconciliation_proof_id = 'legacy-proof' " +
                    "WHERE session_id = 'legacy-session'",
            )
            db.setVersion(5)
        }
        val database = NexusDatabase(context, TEST_DATABASE)
        database.read { db ->
            assertEquals(6, db.version)
            assertEquals(
                "LEGACY_UNVERIFIED",
                db.rawQuery(
                    "SELECT evidence_state FROM index_reconciliation_runs WHERE proof_id = 'legacy-proof'",
                    null,
                ).use { cursor -> check(cursor.moveToFirst()); cursor.getString(0) },
            )
            assertEquals(
                "LEGACY_UNVERIFIED",
                db.rawQuery(
                    "SELECT reconciliation_result FROM index_sessions WHERE session_id = 'legacy-session'",
                    null,
                ).use { cursor -> check(cursor.moveToFirst()); cursor.getString(0) },
            )
            assertEquals(1, count(db, "index_page_commits", null))
            assertEquals(1, count(db, "index_directory_work", "reconciliation_eligible = 0"))
        }
        val result = SqliteFileIndexStore(database).completeSession(
            CompleteIndexSessionRequest("legacy-session", 1L),
        )
        assertFalse(result.reconciled)
        runBlocking { database.close() }
    }

    private fun createSchema4Database(pointerRevision: Long, populated: Boolean) {
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(TEST_DATABASE), null).use { db ->
            db.execSQL(NexusDatabase.CREATE_STORAGE_SOURCES_V2)
            db.execSQL(NexusDatabase.CREATE_STORAGE_SOURCES_INDEX)
            NexusDatabase.INDEX_SCHEMA_STATEMENTS.forEach(db::execSQL)
            NexusDatabase.SCHEMA4_DDL_STATEMENTS.forEach(db::execSQL)
            db.execSQL(
                "INSERT INTO index_sessions (" +
                    "session_id, provider_id, source_id, generation, kind, state, access_scope, " +
                    "started_at_epoch_millis, completed_at_epoch_millis, updated_at_epoch_millis, " +
                    "directories_discovered, identity_schema_version, directory_schema_version, " +
                    "session_schema_version, fencing_token, owner_id, lease_expires_at_epoch_millis, " +
                    "reconciliation_result) VALUES ('legacy-session', 'media-store', 'source', 1, " +
                    "'INCREMENTAL', 'COMPLETED', 'UNKNOWN', 1, 1, 1, 1, 1, 1, 1, 1, NULL, NULL, 'COMPLETED')",
            )
            db.execSQL(
                "INSERT INTO index_session_roots (" +
                    "session_id, generation, root_directory_key, root_identity_kind, provider_directory_id, " +
                    "volume_id, requested_access_scope, identity_schema_version, directory_schema_version, " +
                    "session_schema_version) VALUES ('legacy-session', 1, ?, 'SOURCE_ROOT', NULL, 'volume', " +
                    "'UNKNOWN', 1, 1, 1)",
                arrayOf(root.directoryKey),
            )
            db.execSQL(
                "INSERT INTO index_source_runtime (" +
                    "provider_id, source_id, generation, active_session_id, fencing_token, updated_at_epoch_millis) " +
                    "VALUES ('media-store', 'source', 1, 'legacy-session', 1, 1)",
            )
            db.execSQL(
                "INSERT INTO index_session_access_snapshots (" +
                    "session_id, generation, access_revision, access_state, coverage_granted, " +
                    "coverage_root_directory_key, coverage_requested_scope, created_at_epoch_millis) " +
                    "VALUES ('legacy-session', 1, 1, 'ACCESSIBLE', 1, ?, 'UNKNOWN', 1)",
                arrayOf(root.directoryKey),
            )
            db.execSQL(
                "INSERT INTO index_session_access (session_id, generation, access_revision) " +
                    "VALUES ('legacy-session', 1, ?)",
                arrayOf(pointerRevision),
            )
            if (populated) insertPopulatedLegacyRows(db)
            NexusDatabase.SCHEMA4_TRIGGER_STATEMENTS.forEach(db::execSQL)
            db.setVersion(4)
        }
    }

    private fun insertPopulatedLegacyRows(db: SQLiteDatabase) {
        db.execSQL(
            "INSERT INTO index_directory_work (" +
                "work_id, session_id, generation, provider_id, source_id, directory_key, root_directory_key, " +
                "directory_identity_kind, provider_directory_id, volume_id, required_traversal, execution_state, " +
                "terminal_outcome, enumeration_id, terminal_enumeration_id, access_revision, access_block_reason, " +
                "claim_owner_id, claim_lease_expires_at_epoch_millis, claim_fencing_token, active_attempt_id, " +
                "last_committed_page_index, terminal_page_index, resume_compatible, resource_limit_stop, " +
                "failure_fatal, consistency_class, reconciliation_eligible, scope_proven, created_at_epoch_millis, " +
                "updated_at_epoch_millis) VALUES ('work-1', 'legacy-session', 1, 'media-store', 'source', ?, ?, " +
                "'SOURCE_ROOT', NULL, 'volume', 1, 'COMPLETED', 'COMPLETED', 'enum-1', 'enum-1', 1, 'NONE', " +
                "NULL, NULL, 1, NULL, 0, 0, 1, 0, 0, 'SNAPSHOT_GUARANTEED', 1, 1, 1, 1)",
            arrayOf(root.directoryKey, root.directoryKey),
        )
        for ((attemptId, pageIndex, state, inputToken) in listOf(
            listOf<Any?>("attempt-v1", 0, "COMMITTED", null),
            listOf<Any?>("attempt-unresolved", 1, "RECEIVED", "next"),
        )) {
            db.execSQL(
                "INSERT INTO index_page_attempts (" +
                    "attempt_id, session_id, generation, work_id, directory_key, enumeration_id, page_index, " +
                    "input_token, input_token_version, page_size, state, session_fencing_token, " +
                    "claim_fencing_token, access_revision, payload_hash, canonical_serialization_version, " +
                    "created_at_epoch_millis, updated_at_epoch_millis) VALUES (?, 'legacy-session', 1, 'work-1', ?, " +
                    "'enum-1', ?, ?, 1, 100, ?, 1, 1, 1, 'hash-v1', 1, 1, 1)",
                arrayOf(attemptId, root.directoryKey, pageIndex, inputToken, state),
            )
        }
        db.execSQL(
            "INSERT INTO index_page_commits (" +
                "commit_id, session_id, generation, directory_key, page_index, page_token, next_page_token, " +
                "token_version, committed_at_epoch_millis, attempt_id, work_id, enumeration_id, input_token, " +
                "input_token_version, page_size, payload_hash, canonical_serialization_version, " +
                "session_fencing_token, claim_fencing_token, access_revision) VALUES " +
                "('commit-v1', 'legacy-session', 1, ?, 0, NULL, NULL, 1, 1, 'attempt-v1', 'work-1', " +
                "'enum-1', NULL, 1, 100, 'hash-v1', 1, 1, 1, 1)",
            arrayOf(root.directoryKey),
        )
        db.execSQL(
            "INSERT INTO index_directory_discoveries (" +
                "discovery_id, session_id, generation, parent_work_id, parent_directory_key, child_directory_key, " +
                "child_work_id, discovery_ordinal, created_at_epoch_millis) VALUES " +
                "('discovery-1', 'legacy-session', 1, 'work-1', ?, 'child-key', NULL, 1, 1)",
            arrayOf(root.directoryKey),
        )
        db.execSQL(
            "INSERT INTO index_identity_conflicts (" +
                "conflict_id, session_id, generation, provider_id, source_id, reason, state, created_at_epoch_millis) " +
                "VALUES ('conflict-1', 'legacy-session', 1, 'media-store', 'source', " +
                "'LOCATION_COLLISION', 'OPEN', 1)",
        )
        db.execSQL(
            "INSERT INTO indexed_files (" +
                "record_id, provider_id, source_id, identity_schema_version, identity_kind, is_directory, " +
                "capabilities, unknown_metadata_fields, lifecycle_state, first_observed_at_epoch_millis, " +
                "last_observed_at_epoch_millis, last_session_generation, parent_directory_key, display_name, " +
                "reconciliation_session_id, reconciliation_generation) VALUES " +
                "('record-1', 'media-store', 'source', 1, 'UNKNOWN', 0, " +
                "'UNKNOWN,UNKNOWN,UNKNOWN,UNKNOWN', '', 'STALE_CANDIDATE', 1, 1, 0, ?, 'legacy-stale', " +
                "'legacy-session', 1)",
            arrayOf(root.directoryKey),
        )
    }

    private fun count(db: SQLiteDatabase, table: String, selection: String?): Int = db.rawQuery(
        "SELECT COUNT(*) FROM $table${selection?.let { " WHERE $it" } ?: ""}",
        null,
    ).use { cursor ->
        check(cursor.moveToFirst())
        cursor.getInt(0)
    }

    private fun hasColumn(db: SQLiteDatabase, table: String, column: String): Boolean =
        db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            var found = false
            while (cursor.moveToNext()) {
                if (cursor.getString(1) == column) found = true
            }
            found
        }

    private val root = DirectoryIdentity.sourceRoot(PROVIDER, SOURCE, VOLUME)

    private companion object {
        const val TEST_DATABASE = "nexus-schema5-remediation-migration-test.db"
        const val PROVIDER = "media-store"
        const val SOURCE = "source"
        const val VOLUME = "volume"
    }
}
