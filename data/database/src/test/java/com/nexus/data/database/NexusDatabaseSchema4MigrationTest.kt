package com.nexus.data.database

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import com.nexus.core.models.DirectoryIdentity
import com.nexus.core.models.IndexFailureReason
import com.nexus.core.models.IndexSessionKind
import com.nexus.core.models.IndexSessionState
import com.nexus.core.models.StorageSourceAccessState
import com.nexus.core.models.StorageSourceKind
import com.nexus.core.storageapi.CancelIndexSessionRequest
import com.nexus.core.storageapi.FileIndexException
import com.nexus.core.storageapi.IndexPageCommit
import com.nexus.core.storageapi.RefreshAccessSnapshotRequest
import com.nexus.core.storageapi.ResumeIndexSessionRequest
import com.nexus.core.storageapi.StartIndexSessionRequest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
class NexusDatabaseSchema4MigrationTest {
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
    fun validLegacyRunningSessionIsRecoveredWithoutFabricatingOwnership() = runBlocking {
        val directory = DirectoryIdentity.providerDirectory(PROVIDER, SOURCE, VOLUME, "directory")
        createLegacyDatabase(
            LegacySpec(
                provider = PROVIDER,
                source = SOURCE,
                sessionId = "legacy-session",
                resumeDirectory = directory,
                withHistory = true,
            ),
        )
        val database = NexusDatabase(context, TEST_DATABASE)
        database.read { db ->
            assertEquals(5, db.version)
            val session = querySession(db, "legacy-session")
            assertTrue(session.moveToFirst())
            assertEquals(IndexSessionState.NEEDS_REVALIDATION.name, session.getString(0))
            assertEquals(IndexFailureReason.REVALIDATION_REQUIRED.name, session.getString(1))
            assertTrue(session.isNull(2))
            assertTrue(session.isNull(3))
            assertTrue(session.isNull(4))
            assertEquals(7, session.getInt(5))
            assertEquals("resume-token", session.getString(6))
            session.close()
            val runtime = db.rawQuery(
                "SELECT active_session_id, generation, fencing_token FROM index_source_runtime " +
                    "WHERE provider_id = ? AND source_id = ?",
                arrayOf(PROVIDER, SOURCE),
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("legacy-session", cursor.getString(0))
                assertEquals(1L, cursor.getLong(1))
                assertTrue(cursor.isNull(2))
            }
            assertEquals(1, count(db, "index_page_commits"))
            assertEquals(1, count(db, "index_observations"))
            assertEquals(0, count(db, "index_session_access_snapshots"))
            assertEquals(0, count(db, "index_page_attempts"))
        }
        val store = SqliteFileIndexStore(database)
        assertThrows(FileIndexException::class.java) {
            runBlocking { store.resumeSession(ResumeIndexSessionRequest("legacy-session")) }
        }
        assertThrows(SQLiteException::class.java) {
            runBlocking {
                database.writeImmediate { db ->
                    db.insertOrThrow(
                        "index_sessions",
                        null,
                        ContentValues().apply {
                            put("session_id", "legacy-unfenced-start")
                            put("provider_id", PROVIDER)
                            put("source_id", SOURCE)
                            put("generation", 2)
                            put("kind", IndexSessionKind.INCREMENTAL.name)
                            put("state", IndexSessionState.RUNNING.name)
                            put("access_scope", "UNKNOWN")
                            put("started_at_epoch_millis", 1)
                            put("updated_at_epoch_millis", 1)
                            put("identity_schema_version", 1)
                            put("directory_schema_version", 1)
                            put("session_schema_version", 1)
                        },
                    )
                }
            }
        }
        assertThrows(FileIndexException::class.java) {
            runBlocking {
                store.commitPage(
                    IndexPageCommit(
                        commitId = "legacy-write",
                        sessionId = "legacy-session",
                        generation = 1,
                        directory = directory,
                        pageIndex = 0,
                        observations = emptyList(),
                        pageToken = null,
                        nextPageToken = null,
                        tokenVersion = 1,
                    ),
                )
            }
        }
        runBlocking { database.close() }
    }

    @Test
    fun multipleLegacyRunningSessionsAcrossSourcesAreRecovered() = runBlocking {
        createLegacyDatabase(
            LegacySpec(PROVIDER, SOURCE, "session-one"),
            LegacySpec("other-provider", "other-source", "session-two", generation = 4),
        )
        val database = NexusDatabase(context, TEST_DATABASE)
        database.read { db ->
            assertEquals(5, db.version)
            assertEquals(
                IndexSessionState.NEEDS_REVALIDATION.name,
                querySessionState(db, "session-one").use { it.moveToFirst(); it.getString(0) },
            )
            assertEquals(
                IndexSessionState.NEEDS_REVALIDATION.name,
                querySessionState(db, "session-two").use { it.moveToFirst(); it.getString(0) },
            )
        }
        runBlocking { database.close() }
    }

    @Test
    fun missingRuntimeRowAbortsMigration() = assertMigrationFails(
        LegacySpec(PROVIDER, SOURCE, "legacy-session", runtime = false),
    )

    @Test
    fun mismatchedRuntimeSessionIdAbortsMigration() = assertMigrationFails(
        LegacySpec(PROVIDER, SOURCE, "legacy-session", activeSessionId = "different"),
    )

    @Test
    fun mismatchedRuntimeGenerationAbortsMigration() = assertMigrationFails(
        LegacySpec(PROVIDER, SOURCE, "legacy-session", runtimeGeneration = 9),
    )

    @Test
    fun mismatchedRuntimeSourceAbortsMigration() = assertMigrationFails(
        LegacySpec(PROVIDER, SOURCE, "legacy-session", runtimeSource = "different"),
    )

    @Test
    fun invalidPersistedEnumAbortsMigration() = assertMigrationFails(
        LegacySpec(PROVIDER, SOURCE, "legacy-session", failureReason = "NOT_AN_ENUM"),
    )

    @Test
    fun failureAfterOneRecoveryUpdateRollsBackEntireMigration() {
        createLegacyDatabase(
            LegacySpec(PROVIDER, SOURCE, "session-one"),
            LegacySpec("other-provider", "other-source", "session-two", runtime = false),
        )
        assertMigrationFails()
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(TEST_DATABASE), null).use { db ->
            assertEquals(3, db.version)
            assertEquals(
                IndexSessionState.RUNNING.name,
                querySessionState(db, "session-one").use { it.moveToFirst(); it.getString(0) },
            )
            assertEquals(
                IndexSessionState.RUNNING.name,
                querySessionState(db, "session-two").use { it.moveToFirst(); it.getString(0) },
            )
            assertEquals(
                0,
                db.rawQuery(
                    "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'index_directory_work'",
                    null,
                ).use { cursor -> cursor.moveToFirst(); cursor.getInt(0) },
            )
        }
    }

    @Test
    fun schemaFourDatabaseUpgradesToFiveWithoutLosingRows() = runBlocking {
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(TEST_DATABASE), null).use { db ->
            db.execSQL(NexusDatabase.CREATE_STORAGE_SOURCES_V2)
            db.execSQL(NexusDatabase.CREATE_STORAGE_SOURCES_INDEX)
            NexusDatabase.INDEX_SCHEMA_STATEMENTS.forEach(db::execSQL)
            NexusDatabase.SCHEMA4_DDL_STATEMENTS.forEach(db::execSQL)
            NexusDatabase.SCHEMA4_TRIGGER_STATEMENTS.forEach(db::execSQL)
            db.execSQL("CREATE TABLE unrelated_records (id TEXT PRIMARY KEY)")
            db.execSQL("INSERT INTO unrelated_records VALUES ('keep')")
            db.setVersion(4)
        }
        val database = NexusDatabase(context, TEST_DATABASE)
        try {
            database.read { db ->
                assertEquals(5, db.version)
                assertEquals(1, count(db, "unrelated_records"))
                assertEquals(
                    1,
                    db.rawQuery(
                        "SELECT COUNT(*) FROM sqlite_master WHERE type = 'trigger' " +
                            "AND name = 'index_session_access_pointer_update_guard'",
                        null,
                    ).use { cursor -> cursor.moveToFirst(); cursor.getInt(0) },
                )
            }
            val store = SqliteFileIndexStore(database)
            val root = DirectoryIdentity.sourceRoot(PROVIDER, SOURCE, VOLUME)
            val session = store.startSession(
                StartIndexSessionRequest(PROVIDER, SOURCE, rootDirectory = root),
            )
            store.bootstrapAccessSnapshotForTest(
                RefreshAccessSnapshotRequest(
                    sessionId = session.sessionId,
                    expectedOwnership = session.ownership!!,
                    accessState = StorageSourceAccessState.ACCESSIBLE,
                    coverageGranted = true,
                    coverageRootDirectoryKey = root.directoryKey,
                    coverageRequestedScope = session.accessScope,
                ),
            )
            assertEquals(
                1,
                database.read { db -> count(db, "index_session_access_snapshots") },
            )
        } finally {
            database.close()
        }
    }

    private fun assertMigrationFails(vararg specs: LegacySpec) {
        if (specs.isNotEmpty()) createLegacyDatabase(*specs)
        val error = runCatching {
            val database = NexusDatabase(context, TEST_DATABASE)
            runBlocking {
                database.read { db ->
                    db.rawQuery("SELECT COUNT(*) FROM index_sessions", null).use { it.moveToFirst() }
                }
                database.close()
            }
        }.exceptionOrNull()
        assertTrue("expected migration failure", error is SQLiteException)
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(TEST_DATABASE), null).use { db ->
            assertEquals(3, db.version)
        }
    }

    private fun createLegacyDatabase(vararg specs: LegacySpec) {
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(TEST_DATABASE), null).use { db ->
            db.execSQL(NexusDatabase.CREATE_STORAGE_SOURCES_V2)
            db.execSQL(NexusDatabase.CREATE_STORAGE_SOURCES_INDEX)
            NexusDatabase.INDEX_SCHEMA_STATEMENTS.forEach(db::execSQL)
            specs.forEach { spec ->
                val directory = spec.resumeDirectory
                    ?: DirectoryIdentity.providerDirectory(spec.provider, spec.source, VOLUME, "directory")
                val values = ContentValues().apply {
                    put("session_id", spec.sessionId)
                    put("provider_id", spec.provider)
                    put("source_id", spec.source)
                    put("generation", spec.generation)
                    put("kind", IndexSessionKind.INCREMENTAL.name)
                    put("state", IndexSessionState.RUNNING.name)
                    put("access_scope", "UNKNOWN")
                    put("started_at_epoch_millis", 1)
                    put("updated_at_epoch_millis", 1)
                    put("directories_discovered", 7)
                    put("identity_schema_version", 1)
                    put("directory_schema_version", 1)
                    put("session_schema_version", 1)
                    if (spec.failureReason != null) put("failure_reason", spec.failureReason)
                    if (spec.withHistory) {
                        put("resume_directory_key", directory.directoryKey)
                        put("resume_directory_identity_kind", directory.kind.name)
                        put("resume_provider_directory_id", directory.providerDirectoryId)
                        put("resume_volume_id", directory.volumeId)
                        put("resume_page_index", 3)
                        put("resume_page_token", "resume-token")
                        put("resume_token_version", 1)
                        put("resume_identity_schema_version", 1)
                        put("resume_directory_schema_version", 1)
                        put("resume_session_schema_version", 1)
                    }
                }
                db.insertOrThrow("index_sessions", null, values)
                if (spec.withHistory) {
                    db.insertOrThrow(
                        "index_page_commits",
                        null,
                        ContentValues().apply {
                            put("commit_id", "legacy-commit")
                            put("session_id", spec.sessionId)
                            put("generation", spec.generation)
                            put("directory_key", directory.directoryKey)
                            put("page_index", 0)
                            put("token_version", 1)
                            put("committed_at_epoch_millis", 1)
                        },
                    )
                    db.insertOrThrow(
                        "index_observations",
                        null,
                        ContentValues().apply {
                            put("observation_id", "legacy-observation")
                            put("session_id", spec.sessionId)
                            put("generation", spec.generation)
                            put("directory_key", directory.directoryKey)
                            put("page_index", 0)
                            put("row_index", 0)
                            put("observed_at_epoch_millis", 1)
                            put("disposition", "NEW")
                        },
                    )
                }
                if (spec.runtime) {
                    db.insertOrThrow(
                        "index_source_runtime",
                        null,
                        ContentValues().apply {
                            put("provider_id", spec.provider)
                            put("source_id", spec.runtimeSource ?: spec.source)
                            put("generation", spec.runtimeGeneration ?: spec.generation)
                            put("active_session_id", spec.activeSessionId ?: spec.sessionId)
                            put("updated_at_epoch_millis", 1)
                        },
                    )
                }
            }
            db.setVersion(3)
        }
    }

    private fun querySessionState(db: SQLiteDatabase, sessionId: String) = db.rawQuery(
        "SELECT state FROM index_sessions WHERE session_id = ?",
        arrayOf(sessionId),
    )

    private fun querySession(db: SQLiteDatabase, sessionId: String) = db.rawQuery(
        "SELECT state, failure_reason, fencing_token, owner_id, lease_expires_at_epoch_millis, " +
            "directories_discovered, resume_page_token FROM index_sessions WHERE session_id = ?",
        arrayOf(sessionId),
    )

    private fun count(db: SQLiteDatabase, table: String): Int = db.rawQuery(
        "SELECT COUNT(*) FROM $table",
        null,
    ).use { cursor ->
        cursor.moveToFirst()
        cursor.getInt(0)
    }

    private data class LegacySpec(
        val provider: String,
        val source: String,
        val sessionId: String,
        val generation: Long = 1,
        val runtime: Boolean = true,
        val runtimeSource: String? = null,
        val runtimeGeneration: Long? = null,
        val activeSessionId: String? = null,
        val failureReason: String? = null,
        val resumeDirectory: DirectoryIdentity? = null,
        val withHistory: Boolean = false,
    )

    private companion object {
        const val TEST_DATABASE = "nexus-schema4-migration-test.db"
        const val PROVIDER = "media-store"
        const val SOURCE = "source"
        const val VOLUME = "volume"
    }
}
