package com.nexus.data.database

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import com.nexus.core.models.CoverageAccessScope
import com.nexus.core.models.DirectoryEnumerationQuality
import com.nexus.core.models.DirectoryIdentity
import com.nexus.core.models.DirectoryIdentityKind
import com.nexus.core.models.DirectoryScanState
import com.nexus.core.models.IndexFailureReason
import com.nexus.core.models.IndexSessionState
import com.nexus.core.models.StorageSourceAccessState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class NexusDatabase internal constructor(
    context: Context,
    private val databaseName: String,
) {
    constructor(context: Context) : this(context, DATABASE_NAME)

    private val helper = object : SQLiteOpenHelper(
        context.applicationContext,
        databaseName,
        null,
        DATABASE_VERSION,
    ) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(CREATE_STORAGE_SOURCES_V2)
            db.execSQL(CREATE_STORAGE_SOURCES_INDEX)
            createIndexSchema(db)
            createSchema4(db)
            createSchema5(db)
            createSchema6(db)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (newVersion !in 2..6) {
                throw SQLiteException("Unsupported database upgrade: $oldVersion->$newVersion")
            }
            var version = oldVersion
            if (version < 2) {
                if (newVersion < 2) throw SQLiteException("Unsupported database upgrade: $oldVersion->$newVersion")
                migrate1To2(db)
                version = 2
            }
            if (version == 2 && newVersion >= 3) {
                migrate2To3(db)
                version = 3
            }
            if (version == 3 && newVersion >= 4) {
                migrate3To4(db)
                version = 4
            }
            if (version == 4 && newVersion >= 5) {
                migrate4To5(db)
                version = 5
            }
            if (version == 5 && newVersion >= 6) {
                migrate5To6(db)
                version = 6
            }
            if (version != newVersion) {
                throw SQLiteException("Unsupported database upgrade: $oldVersion->$newVersion")
            }
        }

        override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            throw SQLiteException("Database downgrades are not supported: $oldVersion->$newVersion")
        }

        override fun onOpen(db: SQLiteDatabase) {
            if (db.version == DATABASE_VERSION) {
                NexusDatabaseSchema6.validate(
                    db,
                    listOf(CREATE_STORAGE_SOURCES_INDEX) + INDEX_SCHEMA_STATEMENTS +
                        SCHEMA4_DDL_STATEMENTS + SCHEMA5_DDL_STATEMENTS,
                    SCHEMA4_TRIGGER_STATEMENTS + SCHEMA5_TRIGGER_STATEMENTS,
                )
            }
        }

        private fun migrate1To2(db: SQLiteDatabase) {
            db.execSQL("ALTER TABLE storage_sources ADD COLUMN removal_pending INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE storage_sources SET descriptor_schema_version = 2")
            db.execSQL(CREATE_STORAGE_SOURCES_INDEX)
        }

        private fun migrate2To3(db: SQLiteDatabase) {
            createIndexSchema(db)
        }

        private fun migrate3To4(db: SQLiteDatabase) {
            createSchema4(db)
        }

        private fun migrate4To5(db: SQLiteDatabase) {
            createSchema5(db)
        }

        private fun migrate5To6(db: SQLiteDatabase) {
            NexusDatabaseSchema6.migrate(
                db,
                listOf(CREATE_STORAGE_SOURCES_INDEX) + INDEX_SCHEMA_STATEMENTS + SCHEMA4_DDL_STATEMENTS,
                SCHEMA5_DDL_STATEMENTS,
                SCHEMA4_TRIGGER_STATEMENTS,
                SCHEMA5_TRIGGER_STATEMENTS,
                validateUniqueness = { validateSchema4UniquenessDb(it) },
                invalidateEvidence = { invalidateLegacyReconciliationEvidenceDb(it) },
                validateAccess = { validateSchema4AccessStateDb(it) },
                validateRoot = { row ->
                    val kind = row.rootIdentityKind?.let {
                        runCatching { DirectoryIdentityKind.valueOf(it) }.getOrNull()
                    }
                    kind != null && runCatching {
                        DirectoryIdentity(
                            providerId = row.providerId,
                            sourceId = row.sourceId,
                            volumeId = row.volumeId,
                            providerDirectoryId = row.providerDirectoryId,
                            kind = kind,
                            schemaVersion = row.rootDirectorySchemaVersion ?: 0,
                        )
                    }.getOrNull()?.directoryKey == row.rootDirectoryKey &&
                        row.requestedAccessScope == row.accessScope &&
                        row.rootIdentitySchemaVersion == row.identitySchemaVersion &&
                        row.rootDirectorySchemaVersion == row.directorySchemaVersion &&
                        row.rootSessionSchemaVersion == row.sessionSchemaVersion
                },
            )
        }

        private fun createSchema6(db: SQLiteDatabase) {
            migrate5To6(db)
        }

        private fun createIndexSchema(db: SQLiteDatabase) {
            INDEX_SCHEMA_STATEMENTS.forEach(db::execSQL)
        }

        private fun createSchema4(db: SQLiteDatabase) {
            validateLegacyIndexEnums(db)
            SCHEMA4_DDL_STATEMENTS.forEach(db::execSQL)
            recoverLegacyRunningSessions(db)
            SCHEMA4_TRIGGER_STATEMENTS.forEach(db::execSQL)
        }

        private fun validateSchema4UniquenessDb(db: SQLiteDatabase) {
            val checks = listOf(
                "SELECT provider_id, source_id FROM index_sessions WHERE state = 'RUNNING' " +
                    "GROUP BY provider_id, source_id HAVING COUNT(*) > 1" to
                    "Ambiguous legacy active sessions",
                "SELECT session_id, generation, directory_key FROM index_directory_work " +
                    "GROUP BY session_id, generation, directory_key HAVING COUNT(*) > 1" to
                    "Ambiguous legacy directory work",
                "SELECT session_id, generation, discovery_ordinal FROM index_directory_discoveries " +
                    "GROUP BY session_id, generation, discovery_ordinal HAVING COUNT(*) > 1" to
                    "Ambiguous legacy discovery ordinals",
                "SELECT session_id, generation, discovery_id, event_ordinal " +
                    "FROM index_directory_edge_events GROUP BY session_id, generation, discovery_id, event_ordinal " +
                    "HAVING COUNT(*) > 1" to "Ambiguous legacy discovery event ordinals",
                "SELECT discovery_id, event_key FROM index_directory_edge_events " +
                    "GROUP BY discovery_id, event_key HAVING COUNT(*) > 1" to
                    "Ambiguous legacy discovery event keys",
                "SELECT session_id, generation, work_id, enumeration_id, page_index " +
                    "FROM index_page_attempts WHERE state = 'COMMITTED' " +
                    "GROUP BY session_id, generation, work_id, enumeration_id, page_index HAVING COUNT(*) > 1" to
                    "Ambiguous legacy committed attempts",
                "SELECT session_id, generation, work_id, enumeration_id, page_index " +
                    "FROM index_page_commits WHERE attempt_id IS NOT NULL " +
                    "GROUP BY session_id, generation, work_id, enumeration_id, page_index HAVING COUNT(*) > 1" to
                    "Ambiguous legacy page commits",
                "SELECT session_id, directory_key, page_index FROM index_page_commits " +
                    "WHERE attempt_id IS NULL GROUP BY session_id, directory_key, page_index " +
                    "HAVING COUNT(*) > 1" to "Ambiguous legacy page commits",
                "SELECT session_id, directory_key, page_index, row_index FROM index_observations " +
                    "WHERE attempt_id IS NULL GROUP BY session_id, directory_key, page_index, row_index " +
                    "HAVING COUNT(*) > 1" to "Ambiguous legacy observations",
                "SELECT session_id, generation, access_revision FROM index_session_access_snapshots " +
                    "GROUP BY session_id, generation, access_revision HAVING COUNT(*) > 1" to
                    "Ambiguous legacy access snapshots",
            )
            checks.forEach { (query, message) ->
                val duplicates = db.rawQuery("SELECT COUNT(*) FROM ($query)", null).use { cursor ->
                    if (!cursor.moveToFirst()) 0 else cursor.getInt(0)
                }
                if (duplicates != 0) throw SQLiteException(message)
            }
        }

        private fun invalidateLegacyReconciliationEvidenceDb(db: SQLiteDatabase) {
            db.execSQL(
                "UPDATE index_sessions SET reconciliation_proof_id = NULL WHERE " +
                    "reconciliation_proof_id IS NOT NULL AND NOT EXISTS (" +
                    "SELECT 1 FROM index_reconciliation_runs run " +
                    "WHERE run.proof_id = index_sessions.reconciliation_proof_id)"
            )
            db.execSQL(
                "UPDATE indexed_files SET reconciliation_proof_id = NULL WHERE " +
                    "reconciliation_proof_id IS NOT NULL AND NOT EXISTS (" +
                    "SELECT 1 FROM index_reconciliation_runs run " +
                    "WHERE run.proof_id = indexed_files.reconciliation_proof_id)"
            )
            db.execSQL(
                "UPDATE index_sessions SET " +
                    "legacy_reconciliation_result = COALESCE(legacy_reconciliation_result, reconciliation_result), " +
                    "reconciliation_result = 'LEGACY_UNVERIFIED' " +
                    "WHERE reconciliation_result = 'COMPLETED' AND reconciliation_proof_id IS NULL"
            )
            db.execSQL(
                "UPDATE index_directory_work SET reconciliation_eligible = 0 " +
                    "WHERE (terminal_outcome IS NULL OR " +
                    "directory_identity_kind IS NULL OR directory_schema_version IS NULL OR EXISTS (" +
                    "SELECT 1 FROM index_page_commits c " +
                    "LEFT JOIN index_page_attempts a ON a.attempt_id = c.attempt_id " +
                    "WHERE c.work_id = index_directory_work.work_id AND (" +
                    "c.canonical_serialization_version IS NULL OR c.canonical_serialization_version != 2 OR " +
                    "a.attempt_id IS NULL OR a.canonical_serialization_version IS NULL OR " +
                    "a.canonical_serialization_version != 2 OR a.directory_identity_kind IS NULL OR " +
                    "a.directory_schema_version IS NULL OR c.directory_identity_kind IS NULL OR " +
                    "c.directory_schema_version IS NULL OR c.directory_key != index_directory_work.directory_key OR " +
                    "a.directory_key != c.directory_key OR a.work_id != c.work_id OR " +
                    "a.enumeration_id != c.enumeration_id OR a.page_index != c.page_index)))"
            )
            db.execSQL(
                "UPDATE index_directory_work SET reconciliation_eligible = 0 WHERE session_id IN (" +
                    "SELECT session_id FROM index_page_attempts " +
                    "WHERE state IN ('CREATED', 'RUNNING', 'RECEIVED', 'PREPARED'))"
            )
            db.execSQL(
                "UPDATE index_directory_work SET reconciliation_eligible = 0 WHERE session_id IN (" +
                    "SELECT session_id FROM index_identity_conflicts WHERE state = 'OPEN')"
            )
            db.execSQL(
                "UPDATE index_directory_work SET reconciliation_eligible = 0 WHERE session_id IN (" +
                    "SELECT d.session_id FROM index_directory_discoveries d WHERE NOT EXISTS (" +
                    "SELECT 1 FROM index_directory_edge_events e " +
                    "WHERE e.discovery_id = d.discovery_id AND e.session_id = d.session_id " +
                    "AND e.generation = d.generation AND e.coverage_reducing = 0 " +
                    "AND e.disposition IN ('RESOLVED', 'RETRY_SUCCEEDED') AND e.event_ordinal = (" +
                    "SELECT MAX(latest.event_ordinal) FROM index_directory_edge_events latest " +
                    "WHERE latest.discovery_id = d.discovery_id AND latest.session_id = d.session_id " +
                    "AND latest.generation = d.generation)))"
            )
        }

        private fun validateSchema4AccessStateDb(db: SQLiteDatabase) {
            db.rawQuery(
                "SELECT p.session_id, p.generation, p.access_revision, s.access_revision, " +
                    "(SELECT MAX(x.access_revision) FROM index_session_access_snapshots x " +
                    "WHERE x.session_id = p.session_id AND x.generation = p.generation), " +
                    "r.root_directory_key, r.requested_access_scope, s2.access_scope " +
                    "FROM index_session_access p " +
                    "LEFT JOIN index_session_access_snapshots s " +
                    "ON s.session_id = p.session_id AND s.generation = p.generation " +
                    "AND s.access_revision = p.access_revision " +
                    "LEFT JOIN index_session_roots r ON r.session_id = p.session_id " +
                    "AND r.generation = p.generation " +
                    "LEFT JOIN index_sessions s2 ON s2.session_id = p.session_id " +
                    "AND s2.generation = p.generation",
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    if (cursor.isNull(3) || cursor.isNull(4) ||
                        cursor.getLong(2) != cursor.getLong(4) || cursor.isNull(5) ||
                        cursor.isNull(6) || cursor.isNull(7)
                    ) {
                        throw SQLiteException("Legacy access pointer does not reference the current snapshot")
                    }
                }
            }
            var currentSession: String? = null
            var currentGeneration = 0L
            var expectedRevision = 1L
            db.rawQuery(
                "SELECT s.session_id, s.generation, s.access_revision, s.access_state, " +
                    "s.coverage_granted, s.coverage_root_directory_key, s.coverage_requested_scope, " +
                    "p.access_revision, r.root_directory_key, r.requested_access_scope, s2.access_scope " +
                    "FROM index_session_access_snapshots s " +
                    "LEFT JOIN index_session_access p ON p.session_id = s.session_id " +
                    "AND p.generation = s.generation " +
                    "LEFT JOIN index_session_roots r ON r.session_id = s.session_id " +
                    "AND r.generation = s.generation " +
                    "LEFT JOIN index_sessions s2 ON s2.session_id = s.session_id " +
                    "AND s2.generation = s.generation " +
                    "ORDER BY s.session_id, s.generation, s.access_revision",
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val sessionId = cursor.getString(0)
                    val generation = cursor.getLong(1)
                    if (sessionId != currentSession || generation != currentGeneration) {
                        currentSession = sessionId
                        currentGeneration = generation
                        expectedRevision = 1L
                    }
                    if (cursor.isNull(2) || cursor.getLong(2) != expectedRevision ||
                        cursor.isNull(7) || cursor.isNull(8) || cursor.isNull(9) || cursor.isNull(10)
                    ) {
                        throw SQLiteException("Legacy access snapshots are not sequential")
                    }
                    try {
                        StorageSourceAccessState.valueOf(cursor.getString(3))
                        CoverageAccessScope.valueOf(cursor.getString(6))
                    } catch (error: IllegalArgumentException) {
                        throw SQLiteException("Invalid legacy access snapshot enum", error)
                    }
                    val granted = cursor.getInt(4)
                    val coverageRoot = if (cursor.isNull(5)) null else cursor.getString(5)
                    val coverageRequestedScope = if (cursor.isNull(6)) null else cursor.getString(6)
                    val rootKey = cursor.getString(8)
                    val rootRequestedScope = cursor.getString(9)
                    val sessionScope = cursor.getString(10)
                    if ((granted != 0 && granted != 1) || coverageRoot != rootKey ||
                        coverageRequestedScope == null || coverageRequestedScope != rootRequestedScope ||
                        coverageRequestedScope != sessionScope || rootKey == null ||
                        rootRequestedScope.isNullOrEmpty()
                    ) {
                        throw SQLiteException("Legacy access snapshot exceeds requested scope")
                    }
                    expectedRevision++
                }
            }
        }

        private fun createSchema5Round2IfNeeded(db: SQLiteDatabase) {
            if (!schema5Round2Needed(db)) return
            db.beginTransactionNonExclusive()
            try {
                validateSchema4UniquenessDb(db)
                SCHEMA5_DDL_STATEMENTS.forEach { statement ->
                    val trimmed = statement.trim()
                    val alter = Regex("^ALTER TABLE ([A-Za-z0-9_]+) ADD COLUMN ([A-Za-z0-9_]+)")
                        .find(trimmed)
                    val create = Regex("^CREATE TABLE (?:IF NOT EXISTS )?([A-Za-z0-9_]+)")
                        .find(trimmed)
                    val view = Regex("^CREATE VIEW (?:IF NOT EXISTS )?([A-Za-z0-9_]+)")
                        .find(trimmed)
                    when {
                        alter != null && hasColumn(db, alter.groupValues[1], alter.groupValues[2]) -> Unit
                        create != null && tableExists(db, create.groupValues[1]) -> Unit
                        view != null && objectExists(db, "view", view.groupValues[1]) -> Unit
                        else -> db.execSQL(statement)
                    }
                }
                invalidateLegacyReconciliationEvidenceDb(db)
                validateSchema4AccessStateDb(db)
                dropSchema5Triggers(db)
                SCHEMA5_TRIGGER_STATEMENTS.forEach(db::execSQL)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }

        private fun schema5Round2Needed(db: SQLiteDatabase): Boolean {
            SCHEMA5_DDL_STATEMENTS.forEach { statement ->
                val trimmed = statement.trim()
                val alter = Regex("^ALTER TABLE ([A-Za-z0-9_]+) ADD COLUMN ([A-Za-z0-9_]+)")
                    .find(trimmed)
                val create = Regex("^CREATE TABLE (?:IF NOT EXISTS )?([A-Za-z0-9_]+)")
                    .find(trimmed)
                val view = Regex("^CREATE VIEW (?:IF NOT EXISTS )?([A-Za-z0-9_]+)")
                    .find(trimmed)
                if (alter != null && !hasColumn(db, alter.groupValues[1], alter.groupValues[2])) {
                    return true
                }
                if (create != null && !tableExists(db, create.groupValues[1])) return true
                if (view != null && !objectExists(db, "view", view.groupValues[1])) return true
            }
            SCHEMA5_TRIGGER_STATEMENTS.forEach { statement ->
                val name = Regex("^CREATE TRIGGER ([A-Za-z_][A-Za-z0-9_]*)")
                    .find(statement.trim())?.groupValues?.get(1) ?: return true
                if (!triggerExists(db, name)) return true
            }
            return false
        }

        private fun hasColumn(db: SQLiteDatabase, table: String, column: String): Boolean =
            db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
                var found = false
                while (cursor.moveToNext()) {
                    if (cursor.getString(1) == column) found = true
                }
                found
            }

        private fun tableExists(db: SQLiteDatabase, table: String): Boolean = objectExists(db, "table", table)

        private fun triggerExists(db: SQLiteDatabase, trigger: String): Boolean =
            objectExists(db, "trigger", trigger)

        private fun objectExists(db: SQLiteDatabase, type: String, name: String): Boolean =
            db.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type = ? AND name = ?",
                arrayOf(type, name),
            ).use { cursor -> cursor.moveToFirst() }

        private fun dropSchema5Triggers(db: SQLiteDatabase) {
            SCHEMA5_TRIGGER_STATEMENTS.forEach { statement ->
                val name = Regex("^CREATE TRIGGER ([A-Za-z_][A-Za-z0-9_]*)")
                    .find(statement.trim())?.groupValues?.get(1)
                if (name != null) db.execSQL("DROP TRIGGER IF EXISTS $name")
            }
        }

        private fun createSchema5(db: SQLiteDatabase) {
            validateSchema4UniquenessDb(db)
            SCHEMA5_DDL_STATEMENTS.forEach(db::execSQL)
            invalidateLegacyReconciliationEvidenceDb(db)
            validateSchema4AccessStateDb(db)
            SCHEMA5_TRIGGER_STATEMENTS.forEach(db::execSQL)
        }
    }

    suspend fun <T> read(block: (SQLiteDatabase) -> T): T = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        block(helper.readableDatabase)
    }

    suspend fun <T> write(block: (SQLiteDatabase) -> T): T = writeImmediate(block)

    /**
     * Retries acquisition and transaction-body busy failures with a fresh transaction. A busy
     * failure from [SQLiteDatabase.endTransaction] is propagated instead of retried: Android
     * SQLite does not provide a safe way to determine whether that commit completed.
     */
    suspend fun <T> writeImmediate(block: (SQLiteDatabase) -> T): T = withContext(Dispatchers.IO) {
        var busyRetries = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            var db: SQLiteDatabase? = null
            var transactionOpen = false
            var commitAttempted = false
            var retry = false
            var failure: Throwable? = null
            try {
                db = helper.writableDatabase
                db.beginTransactionNonExclusive()
                transactionOpen = true
                val result = block(db)
                currentCoroutineContext().ensureActive()
                db.setTransactionSuccessful()
                commitAttempted = true
                db.endTransaction()
                transactionOpen = false
                return@withContext result
            } catch (error: SQLiteException) {
                failure = error
                if (!commitAttempted && isBusy(error) && busyRetries < MAX_BUSY_RETRIES) {
                    busyRetries++
                    retry = true
                } else {
                    throw error
                }
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                if (transactionOpen) {
                    try {
                        db?.endTransaction()
                    } catch (endError: Throwable) {
                        failure?.addSuppressed(endError)
                        throw (failure ?: endError)
                    }
                }
            }
            if (retry) delay(BUSY_RETRY_DELAY_MILLIS)
        }
        throw IllegalStateException("unreachable")
    }

    suspend fun close() = withContext(Dispatchers.IO) {
        helper.close()
    }

    private fun validateLegacyIndexEnums(db: SQLiteDatabase) {
        try {
            db.rawQuery("SELECT state, failure_reason FROM index_sessions", null).use { cursor ->
                while (cursor.moveToNext()) {
                    IndexSessionState.valueOf(cursor.getString(0))
                    if (!cursor.isNull(1)) IndexFailureReason.valueOf(cursor.getString(1))
                }
            }
            db.rawQuery(
                "SELECT state, enumeration_quality, failure_reason FROM directory_index_states",
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    DirectoryScanState.valueOf(cursor.getString(0))
                    DirectoryEnumerationQuality.valueOf(cursor.getString(1))
                    if (!cursor.isNull(2)) IndexFailureReason.valueOf(cursor.getString(2))
                }
            }
        } catch (error: IllegalArgumentException) {
            throw SQLiteException("Invalid legacy index enum", error)
        }
    }

    private fun recoverLegacyRunningSessions(db: SQLiteDatabase) {
        val sessions = db.rawQuery(
            "SELECT session_id, provider_id, source_id, generation, state, failure_reason, " +
                "completed_at_epoch_millis FROM index_sessions WHERE state = 'RUNNING'",
            null,
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        LegacySession(
                            sessionId = cursor.getString(0),
                            providerId = cursor.getString(1),
                            sourceId = cursor.getString(2),
                            generation = cursor.getLong(3),
                            state = cursor.getString(4),
                            failureReason = if (cursor.isNull(5)) null else cursor.getString(5),
                            completedAt = if (cursor.isNull(6)) null else cursor.getLong(6),
                        ),
                    )
                }
            }
        }
        sessions.forEach { session ->
            try {
                IndexSessionState.valueOf(session.state)
                session.failureReason?.let(IndexFailureReason::valueOf)
            } catch (error: IllegalArgumentException) {
                throw SQLiteException("Invalid legacy index enum", error)
            }
            requireMigration(session.completedAt == null, "Legacy RUNNING session has a completion timestamp")
            val runtime = db.rawQuery(
                "SELECT generation, active_session_id, fencing_token FROM index_source_runtime " +
                    "WHERE provider_id = ? AND source_id = ?",
                arrayOf(session.providerId, session.sourceId),
            ).use { cursor ->
                if (!cursor.moveToFirst()) {
                    null
                } else {
                    val row = Triple(
                        cursor.getLong(0),
                        if (cursor.isNull(1)) null else cursor.getString(1),
                        if (cursor.isNull(2)) null else cursor.getLong(2),
                    )
                    requireMigration(!cursor.moveToNext(), "Ambiguous runtime ownership")
                    row
                }
            }
            val ownership = runtime ?: throw SQLiteException("Missing legacy runtime ownership")
            requireMigration(ownership.first == session.generation, "Legacy runtime generation mismatch")
            requireMigration(ownership.second == session.sessionId, "Legacy runtime session mismatch")
            requireMigration(ownership.third == null, "Legacy runtime unexpectedly fenced")
            val activeCount = countRawDb(
                db,
                "SELECT COUNT(*) FROM index_sessions WHERE provider_id = ? AND source_id = ? " +
                    "AND state = 'RUNNING'",
                arrayOf(session.providerId, session.sourceId),
            )
            requireMigration(activeCount == 1, "Ambiguous legacy active session")
            val now = databaseNowMs(db)
            val sessionValues = ContentValues().apply {
                put("state", IndexSessionState.NEEDS_REVALIDATION.name)
                put("failure_reason", IndexFailureReason.REVALIDATION_REQUIRED.name)
                put("updated_at_epoch_millis", now)
            }
            val sessionUpdated = db.update(
                TABLE_INDEX_SESSIONS,
                sessionValues,
                "session_id = ? AND provider_id = ? AND source_id = ? AND generation = ? " +
                    "AND state = 'RUNNING' AND fencing_token IS NULL",
                arrayOf(
                    session.sessionId,
                    session.providerId,
                    session.sourceId,
                    session.generation.toString(),
                ),
            )
            requireMigration(sessionUpdated == 1, "Legacy session recovery CAS failed")
            val runtimeValues = ContentValues().apply {
                put("updated_at_epoch_millis", now)
            }
            val runtimeUpdated = db.update(
                TABLE_INDEX_SOURCE_RUNTIME,
                runtimeValues,
                "provider_id = ? AND source_id = ? AND generation = ? " +
                    "AND active_session_id = ? AND fencing_token IS NULL",
                arrayOf(
                    session.providerId,
                    session.sourceId,
                    session.generation.toString(),
                    session.sessionId,
                ),
            )
            requireMigration(runtimeUpdated == 1, "Legacy runtime recovery CAS failed")
        }
    }

    private fun requireMigration(condition: Boolean, message: String) {
        if (!condition) throw SQLiteException(message)
    }

    internal companion object {
        const val DATABASE_NAME = "nexus-storage.db"
        const val DATABASE_VERSION = 6
        const val TABLE_STORAGE_SOURCES = "storage_sources"
        const val TABLE_INDEX_SOURCE_RUNTIME = "index_source_runtime"
        const val TABLE_INDEX_SESSIONS = "index_sessions"
        const val TABLE_DIRECTORY_INDEX_STATES = "directory_index_states"
        const val TABLE_INDEXED_FILES = "indexed_files"
        const val TABLE_INDEX_OBSERVATIONS = "index_observations"
        const val TABLE_INDEX_PAGE_COMMITS = "index_page_commits"
        const val TABLE_INDEX_IDENTITY_CONFLICTS = "index_identity_conflicts"
        const val TABLE_INDEX_SESSION_ROOTS = "index_session_roots"
        const val TABLE_INDEX_SESSION_ACCESS = "index_session_access"
        const val TABLE_INDEX_SESSION_ACCESS_SNAPSHOTS = "index_session_access_snapshots"
        const val TABLE_INDEX_DIRECTORY_WORK = "index_directory_work"
        const val TABLE_INDEX_DIRECTORY_DISCOVERIES = "index_directory_discoveries"
        const val TABLE_INDEX_DIRECTORY_EDGE_EVENTS = "index_directory_edge_events"
        const val TABLE_INDEX_PAGE_ATTEMPTS = "index_page_attempts"
        const val TABLE_INDEX_RECONCILIATION_RUNS = "index_reconciliation_runs"
        const val TABLE_INDEX_CONFLICT_ACKNOWLEDGMENTS = "index_conflict_acknowledgments"
        const val MAX_BUSY_RETRIES = 2
        const val BUSY_RETRY_DELAY_MILLIS = 20L

        const val CREATE_STORAGE_SOURCES_V1 = """
            CREATE TABLE storage_sources (
                provider_id TEXT NOT NULL,
                source_id TEXT NOT NULL,
                kind TEXT NOT NULL,
                category TEXT,
                volume_id TEXT,
                display_name TEXT,
                registered_at_epoch_millis INTEGER,
                last_successful_access_check_epoch_millis INTEGER,
                last_access_state TEXT NOT NULL,
                enabled INTEGER NOT NULL,
                descriptor_schema_version INTEGER NOT NULL,
                PRIMARY KEY (provider_id, source_id),
                UNIQUE (provider_id, source_id)
            )
        """

        const val CREATE_STORAGE_SOURCES_V2 = """
            CREATE TABLE storage_sources (
                provider_id TEXT NOT NULL,
                source_id TEXT NOT NULL,
                kind TEXT NOT NULL,
                category TEXT,
                volume_id TEXT,
                display_name TEXT,
                registered_at_epoch_millis INTEGER,
                last_successful_access_check_epoch_millis INTEGER,
                last_access_state TEXT NOT NULL,
                enabled INTEGER NOT NULL,
                removal_pending INTEGER NOT NULL DEFAULT 0,
                descriptor_schema_version INTEGER NOT NULL,
                PRIMARY KEY (provider_id, source_id),
                UNIQUE (provider_id, source_id)
            )
        """

        const val CREATE_STORAGE_SOURCES_INDEX =
            "CREATE INDEX IF NOT EXISTS storage_sources_provider_source_idx ON storage_sources(provider_id, source_id)"

        val INDEX_SCHEMA_STATEMENTS = listOf(
            """
            CREATE TABLE IF NOT EXISTS index_source_runtime (
                provider_id TEXT NOT NULL,
                source_id TEXT NOT NULL,
                generation INTEGER NOT NULL,
                active_session_id TEXT,
                updated_at_epoch_millis INTEGER NOT NULL,
                PRIMARY KEY (provider_id, source_id)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS index_sessions (
                session_id TEXT PRIMARY KEY,
                provider_id TEXT NOT NULL,
                source_id TEXT NOT NULL,
                generation INTEGER NOT NULL,
                kind TEXT NOT NULL,
                state TEXT NOT NULL,
                access_scope TEXT NOT NULL,
                started_at_epoch_millis INTEGER NOT NULL,
                completed_at_epoch_millis INTEGER,
                updated_at_epoch_millis INTEGER NOT NULL,
                current_directory_key TEXT,
                resume_directory_key TEXT,
                resume_directory_identity_kind TEXT,
                resume_provider_directory_id TEXT,
                resume_volume_id TEXT,
                resume_page_index INTEGER,
                resume_page_token TEXT,
                resume_token_version INTEGER,
                resume_identity_schema_version INTEGER,
                resume_directory_schema_version INTEGER,
                resume_session_schema_version INTEGER,
                directories_discovered INTEGER NOT NULL DEFAULT 0,
                directories_completed INTEGER NOT NULL DEFAULT 0,
                directories_failed INTEGER NOT NULL DEFAULT 0,
                items_observed INTEGER NOT NULL DEFAULT 0,
                items_new INTEGER NOT NULL DEFAULT 0,
                items_updated INTEGER NOT NULL DEFAULT 0,
                items_stale INTEGER NOT NULL DEFAULT 0,
                items_incomplete_metadata INTEGER NOT NULL DEFAULT 0,
                identity_conflicts INTEGER NOT NULL DEFAULT 0,
                cancel_requested INTEGER NOT NULL DEFAULT 0,
                failure_reason TEXT,
                identity_schema_version INTEGER NOT NULL,
                directory_schema_version INTEGER NOT NULL,
                session_schema_version INTEGER NOT NULL
            )
            """,
            """
            CREATE UNIQUE INDEX IF NOT EXISTS index_sessions_one_active
            ON index_sessions(provider_id, source_id) WHERE state = 'RUNNING'
            """,
            """
            CREATE INDEX IF NOT EXISTS index_sessions_source_generation
            ON index_sessions(provider_id, source_id, generation)
            """,
            """
            CREATE TABLE IF NOT EXISTS directory_index_states (
                provider_id TEXT NOT NULL,
                source_id TEXT NOT NULL,
                directory_key TEXT NOT NULL,
                directory_identity_kind TEXT NOT NULL,
                provider_directory_id TEXT,
                volume_id TEXT,
                directory_schema_version INTEGER NOT NULL,
                session_id TEXT,
                generation INTEGER NOT NULL,
                state TEXT NOT NULL,
                last_page_index INTEGER NOT NULL DEFAULT -1,
                next_page_token TEXT,
                token_version INTEGER NOT NULL DEFAULT 1,
                enumeration_quality TEXT NOT NULL,
                failure_reason TEXT,
                updated_at_epoch_millis INTEGER NOT NULL,
                completed_at_epoch_millis INTEGER,
                reconciled_at_epoch_millis INTEGER,
                identity_schema_version INTEGER NOT NULL,
                session_schema_version INTEGER NOT NULL,
                PRIMARY KEY (provider_id, source_id, directory_key)
            )
            """,
            """
            CREATE INDEX IF NOT EXISTS directory_index_states_session
            ON directory_index_states(session_id, generation, state)
            """,
            """
            CREATE TABLE IF NOT EXISTS indexed_files (
                record_id TEXT PRIMARY KEY,
                provider_id TEXT NOT NULL,
                source_id TEXT NOT NULL,
                identity_schema_version INTEGER NOT NULL,
                identity_kind TEXT NOT NULL,
                provider_document_id TEXT,
                volume_id TEXT,
                provider_identity_key TEXT,
                current_location_key TEXT,
                locator_kind TEXT,
                locator_provider_document_id TEXT,
                locator_opaque_value TEXT,
                location_observed_at_epoch_millis INTEGER,
                parent_directory_key TEXT,
                parent_record_id TEXT,
                parent_identity_kind TEXT,
                parent_provider_directory_id TEXT,
                parent_volume_id TEXT,
                parent_directory_schema_version INTEGER,
                display_name TEXT,
                mime_type TEXT,
                is_directory INTEGER NOT NULL,
                size_bytes INTEGER,
                last_modified_epoch_millis INTEGER,
                created_epoch_millis INTEGER,
                capabilities TEXT NOT NULL,
                unknown_metadata_fields TEXT NOT NULL,
                incomplete_metadata INTEGER NOT NULL DEFAULT 0,
                lifecycle_state TEXT NOT NULL,
                first_observed_at_epoch_millis INTEGER NOT NULL,
                last_observed_at_epoch_millis INTEGER NOT NULL,
                last_session_id TEXT,
                last_session_generation INTEGER NOT NULL DEFAULT 0,
                reconciliation_session_id TEXT,
                reconciliation_generation INTEGER NOT NULL DEFAULT 0
            )
            """,
            """
            CREATE UNIQUE INDEX IF NOT EXISTS indexed_files_provider_identity
            ON indexed_files(provider_id, source_id, provider_identity_key)
            WHERE provider_identity_key IS NOT NULL
            """,
            """
            CREATE INDEX IF NOT EXISTS indexed_files_parent
            ON indexed_files(provider_id, source_id, parent_directory_key)
            """,
            """
            CREATE INDEX IF NOT EXISTS indexed_files_reconciliation
            ON indexed_files(provider_id, source_id, last_session_generation, parent_directory_key)
            """,
            """
            CREATE INDEX IF NOT EXISTS indexed_files_location
            ON indexed_files(provider_id, source_id, current_location_key)
            """,
            """
            CREATE INDEX IF NOT EXISTS indexed_files_session
            ON indexed_files(last_session_id, last_session_generation)
            """,
            """
            CREATE TABLE IF NOT EXISTS index_observations (
                observation_id TEXT PRIMARY KEY,
                session_id TEXT NOT NULL,
                generation INTEGER NOT NULL,
                directory_key TEXT NOT NULL,
                page_index INTEGER NOT NULL,
                row_index INTEGER NOT NULL,
                record_id TEXT,
                provider_identity_key TEXT,
                locator_kind TEXT,
                locator_provider_document_id TEXT,
                locator_opaque_value TEXT,
                volume_id TEXT,
                observed_at_epoch_millis INTEGER NOT NULL,
                disposition TEXT NOT NULL
            )
            """,
            """
            CREATE UNIQUE INDEX IF NOT EXISTS index_observations_coordinates
            ON index_observations(session_id, directory_key, page_index, row_index)
            """,
            """
            CREATE INDEX IF NOT EXISTS index_observations_session_directory
            ON index_observations(session_id, generation, directory_key)
            """,
            """
            CREATE INDEX IF NOT EXISTS index_observations_record
            ON index_observations(record_id, observed_at_epoch_millis)
            """,
            """
            CREATE TABLE IF NOT EXISTS index_page_commits (
                commit_id TEXT PRIMARY KEY,
                session_id TEXT NOT NULL,
                generation INTEGER NOT NULL,
                directory_key TEXT NOT NULL,
                page_index INTEGER NOT NULL,
                page_token TEXT,
                next_page_token TEXT,
                token_version INTEGER NOT NULL,
                committed_at_epoch_millis INTEGER NOT NULL
            )
            """,
            """
            CREATE UNIQUE INDEX IF NOT EXISTS index_page_commits_coordinates
            ON index_page_commits(session_id, directory_key, page_index)
            """,
            """
            CREATE TABLE IF NOT EXISTS index_identity_conflicts (
                conflict_id TEXT PRIMARY KEY,
                session_id TEXT NOT NULL,
                generation INTEGER NOT NULL,
                observation_id TEXT,
                existing_record_id TEXT,
                provider_id TEXT,
                source_id TEXT,
                incoming_provider_id TEXT,
                incoming_source_id TEXT,
                incoming_identity_kind TEXT,
                incoming_identity_schema_version INTEGER,
                incoming_provider_document_id TEXT,
                incoming_volume_id TEXT,
                incoming_location_observed_at_epoch_millis INTEGER,
                incoming_locator_kind TEXT,
                incoming_locator_provider_document_id TEXT,
                incoming_locator_opaque_value TEXT,
                reason TEXT NOT NULL,
                state TEXT NOT NULL,
                created_at_epoch_millis INTEGER NOT NULL
            )
            """,
            """
            CREATE INDEX IF NOT EXISTS index_identity_conflicts_session
            ON index_identity_conflicts(session_id, generation)
            """,
        )

        val SCHEMA4_DDL_STATEMENTS = listOf(
            "ALTER TABLE index_sessions ADD COLUMN fencing_token INTEGER",
            "ALTER TABLE index_sessions ADD COLUMN owner_id TEXT",
            "ALTER TABLE index_sessions ADD COLUMN lease_expires_at_epoch_millis INTEGER",
            "ALTER TABLE index_sessions ADD COLUMN reconciliation_result TEXT",
            "ALTER TABLE index_source_runtime ADD COLUMN fencing_token INTEGER",
            "ALTER TABLE index_page_commits ADD COLUMN attempt_id TEXT",
            "ALTER TABLE index_page_commits ADD COLUMN work_id TEXT",
            "ALTER TABLE index_page_commits ADD COLUMN enumeration_id TEXT",
            "ALTER TABLE index_page_commits ADD COLUMN input_token TEXT",
            "ALTER TABLE index_page_commits ADD COLUMN input_token_version INTEGER",
            "ALTER TABLE index_page_commits ADD COLUMN page_size INTEGER",
            "ALTER TABLE index_page_commits ADD COLUMN payload_hash TEXT",
            "ALTER TABLE index_page_commits ADD COLUMN canonical_serialization_version INTEGER",
            "ALTER TABLE index_page_commits ADD COLUMN session_fencing_token INTEGER",
            "ALTER TABLE index_page_commits ADD COLUMN claim_fencing_token INTEGER",
            "ALTER TABLE index_page_commits ADD COLUMN access_revision INTEGER",
            "ALTER TABLE index_observations ADD COLUMN attempt_id TEXT",
            "ALTER TABLE index_observations ADD COLUMN work_id TEXT",
            "ALTER TABLE index_observations ADD COLUMN enumeration_id TEXT",
            """
            CREATE TABLE index_session_roots (
                session_id TEXT NOT NULL,
                generation INTEGER NOT NULL,
                root_directory_key TEXT,
                root_identity_kind TEXT,
                provider_directory_id TEXT,
                volume_id TEXT,
                requested_access_scope TEXT NOT NULL,
                identity_schema_version INTEGER NOT NULL,
                directory_schema_version INTEGER NOT NULL,
                session_schema_version INTEGER NOT NULL,
                PRIMARY KEY (session_id, generation)
            )
            """,
            """
            CREATE TABLE index_session_access_snapshots (
                session_id TEXT NOT NULL,
                generation INTEGER NOT NULL,
                access_revision INTEGER NOT NULL,
                access_state TEXT NOT NULL,
                coverage_granted INTEGER NOT NULL,
                coverage_root_directory_key TEXT,
                coverage_requested_scope TEXT NOT NULL,
                created_at_epoch_millis INTEGER NOT NULL,
                PRIMARY KEY (session_id, generation, access_revision)
            )
            """,
            """
            CREATE TABLE index_session_access (
                session_id TEXT NOT NULL,
                generation INTEGER NOT NULL,
                access_revision INTEGER NOT NULL,
                PRIMARY KEY (session_id, generation)
            )
            """,
            """
            CREATE TABLE index_directory_work (
                work_id TEXT PRIMARY KEY,
                session_id TEXT NOT NULL,
                generation INTEGER NOT NULL,
                provider_id TEXT NOT NULL,
                source_id TEXT NOT NULL,
                directory_key TEXT NOT NULL,
                root_directory_key TEXT,
                directory_identity_kind TEXT NOT NULL,
                provider_directory_id TEXT,
                volume_id TEXT,
                required_traversal INTEGER NOT NULL DEFAULT 1,
                execution_state TEXT NOT NULL,
                terminal_outcome TEXT,
                enumeration_id TEXT NOT NULL,
                terminal_enumeration_id TEXT,
                access_revision INTEGER,
                access_block_reason TEXT NOT NULL DEFAULT 'NONE',
                claim_owner_id TEXT,
                claim_lease_expires_at_epoch_millis INTEGER,
                claim_fencing_token INTEGER NOT NULL DEFAULT 1,
                active_attempt_id TEXT,
                last_committed_page_index INTEGER NOT NULL DEFAULT -1,
                terminal_page_index INTEGER,
                resume_compatible INTEGER NOT NULL DEFAULT 1,
                resource_limit_stop INTEGER NOT NULL DEFAULT 0,
                failure_fatal INTEGER NOT NULL DEFAULT 0,
                consistency_class TEXT NOT NULL DEFAULT 'UNKNOWN',
                reconciliation_eligible INTEGER NOT NULL DEFAULT 0,
                scope_proven INTEGER NOT NULL DEFAULT 0,
                created_at_epoch_millis INTEGER NOT NULL,
                updated_at_epoch_millis INTEGER NOT NULL,
                UNIQUE (session_id, generation, directory_key)
            )
            """,
            """
            CREATE INDEX index_directory_work_session
            ON index_directory_work(session_id, generation, required_traversal)
            """,
            """
            CREATE TABLE index_directory_discoveries (
                discovery_id TEXT PRIMARY KEY,
                session_id TEXT NOT NULL,
                generation INTEGER NOT NULL,
                parent_work_id TEXT,
                parent_directory_key TEXT NOT NULL,
                child_directory_key TEXT,
                child_work_id TEXT,
                discovery_ordinal INTEGER NOT NULL,
                created_at_epoch_millis INTEGER NOT NULL,
                UNIQUE (session_id, generation, discovery_ordinal)
            )
            """,
            """
            CREATE TABLE index_directory_edge_events (
                event_id TEXT PRIMARY KEY,
                discovery_id TEXT NOT NULL,
                session_id TEXT NOT NULL,
                generation INTEGER NOT NULL,
                event_key TEXT NOT NULL,
                event_ordinal INTEGER NOT NULL,
                disposition TEXT NOT NULL,
                coverage_reducing INTEGER NOT NULL,
                created_at_epoch_millis INTEGER NOT NULL,
                UNIQUE (discovery_id, event_key),
                UNIQUE (session_id, generation, discovery_id, event_ordinal)
            )
            """,
            """
            CREATE TABLE index_page_attempts (
                attempt_id TEXT PRIMARY KEY,
                session_id TEXT NOT NULL,
                generation INTEGER NOT NULL,
                work_id TEXT NOT NULL,
                directory_key TEXT NOT NULL,
                enumeration_id TEXT NOT NULL,
                page_index INTEGER NOT NULL,
                input_token TEXT,
                input_token_version INTEGER NOT NULL,
                page_size INTEGER NOT NULL,
                state TEXT NOT NULL,
                session_fencing_token INTEGER NOT NULL,
                claim_fencing_token INTEGER NOT NULL,
                access_revision INTEGER NOT NULL,
                payload_hash TEXT NOT NULL,
                canonical_serialization_version INTEGER NOT NULL,
                created_at_epoch_millis INTEGER NOT NULL,
                updated_at_epoch_millis INTEGER NOT NULL
            )
            """,
            """
            CREATE UNIQUE INDEX index_page_attempts_committed_coordinates
            ON index_page_attempts(session_id, generation, work_id, enumeration_id, page_index)
            WHERE state = 'COMMITTED'
            """,
            "DROP INDEX IF EXISTS index_page_commits_coordinates",
            """
            CREATE UNIQUE INDEX index_page_commits_coordinates
            ON index_page_commits(session_id, directory_key, page_index)
            WHERE attempt_id IS NULL
            """,
            """
            CREATE UNIQUE INDEX index_page_commits_attempt_coordinates
            ON index_page_commits(session_id, generation, work_id, enumeration_id, page_index)
            WHERE attempt_id IS NOT NULL
            """,
            "DROP INDEX IF EXISTS index_observations_coordinates",
            """
            CREATE UNIQUE INDEX index_observations_coordinates
            ON index_observations(session_id, directory_key, page_index, row_index)
            WHERE attempt_id IS NULL
            """,
            """
            CREATE UNIQUE INDEX index_observations_attempt_coordinates
            ON index_observations(attempt_id, row_index)
            WHERE attempt_id IS NOT NULL
            """,
        )

        val SCHEMA4_TRIGGER_STATEMENTS = listOf(
            """
            CREATE TRIGGER index_sessions_running_insert_guard
            BEFORE INSERT ON index_sessions
            WHEN NEW.state = 'RUNNING' AND (
                NEW.fencing_token IS NULL OR NEW.owner_id IS NULL OR
                NEW.lease_expires_at_epoch_millis IS NULL
            )
            BEGIN SELECT RAISE(ABORT, 'unfenced RUNNING session'); END
            """,
            """
            CREATE TRIGGER index_sessions_running_update_guard
            BEFORE UPDATE OF state, fencing_token, owner_id, lease_expires_at_epoch_millis
            ON index_sessions
            WHEN NEW.state = 'RUNNING' AND (
                NEW.fencing_token IS NULL OR NEW.owner_id IS NULL OR
                NEW.lease_expires_at_epoch_millis IS NULL
            )
            BEGIN SELECT RAISE(ABORT, 'unfenced RUNNING session'); END
            """,
            """
            CREATE TRIGGER index_sessions_nonrunning_clear_guard
            BEFORE UPDATE OF state, owner_id, lease_expires_at_epoch_millis ON index_sessions
            WHEN NEW.state != 'RUNNING' AND (
                NEW.owner_id IS NOT NULL OR NEW.lease_expires_at_epoch_millis IS NOT NULL
            )
            BEGIN SELECT RAISE(ABORT, 'non-RUNNING session retains ownership'); END
            """,
            """
            CREATE TRIGGER index_sessions_identity_immutable
            BEFORE UPDATE OF session_id, provider_id, source_id, generation ON index_sessions
            WHEN OLD.session_id IS NOT NEW.session_id OR OLD.provider_id IS NOT NEW.provider_id OR
                OLD.source_id IS NOT NEW.source_id OR OLD.generation IS NOT NEW.generation
            BEGIN SELECT RAISE(ABORT, 'session identity is immutable'); END
            """,
            """
            CREATE TRIGGER index_sessions_immutable_delete
            BEFORE DELETE ON index_sessions
            BEGIN SELECT RAISE(ABORT, 'session history is append-only'); END
            """,
            """
            CREATE TRIGGER index_sessions_scope_immutable
            BEFORE UPDATE OF access_scope ON index_sessions
            WHEN OLD.access_scope IS NOT NEW.access_scope
            BEGIN SELECT RAISE(ABORT, 'requested scope is immutable'); END
            """,
            """
            CREATE TRIGGER index_sessions_insert_conflict_guard
            BEFORE INSERT ON index_sessions
            WHEN EXISTS(SELECT 1 FROM index_sessions WHERE session_id = NEW.session_id) OR
                (NEW.state = 'RUNNING' AND EXISTS(
                    SELECT 1 FROM index_sessions WHERE provider_id = NEW.provider_id
                    AND source_id = NEW.source_id AND state = 'RUNNING'
                ))
            BEGIN SELECT RAISE(ABORT, 'session insert conflict'); END
            """,
            """
            CREATE TRIGGER index_source_runtime_insert_conflict_guard
            BEFORE INSERT ON index_source_runtime
            WHEN EXISTS(
                SELECT 1 FROM index_source_runtime WHERE provider_id = NEW.provider_id
                AND source_id = NEW.source_id
            )
            BEGIN SELECT RAISE(ABORT, 'runtime insert conflict'); END
            """,
            """
            CREATE TRIGGER index_session_roots_insert_conflict_guard
            BEFORE INSERT ON index_session_roots
            WHEN EXISTS(
                SELECT 1 FROM index_session_roots WHERE session_id = NEW.session_id
                AND generation = NEW.generation
            )
            BEGIN SELECT RAISE(ABORT, 'requested root insert conflict'); END
            """,
            """
            CREATE TRIGGER index_session_roots_immutable_update
            BEFORE UPDATE ON index_session_roots
            BEGIN SELECT RAISE(ABORT, 'requested root is immutable'); END
            """,
            """
            CREATE TRIGGER index_session_roots_immutable_delete
            BEFORE DELETE ON index_session_roots
            BEGIN SELECT RAISE(ABORT, 'requested root is immutable'); END
            """,
            """
            CREATE TRIGGER index_session_access_insert_conflict_guard
            BEFORE INSERT ON index_session_access
            WHEN EXISTS(
                SELECT 1 FROM index_session_access WHERE session_id = NEW.session_id
                AND generation = NEW.generation
            )
            BEGIN SELECT RAISE(ABORT, 'access pointer insert conflict'); END
            """,
            """
            CREATE TRIGGER index_session_access_immutable_delete
            BEFORE DELETE ON index_session_access
            BEGIN SELECT RAISE(ABORT, 'access pointer is append-only'); END
            """,
            """
            CREATE TRIGGER index_session_access_snapshots_insert_conflict_guard
            BEFORE INSERT ON index_session_access_snapshots
            WHEN EXISTS(
                SELECT 1 FROM index_session_access_snapshots WHERE session_id = NEW.session_id
                AND generation = NEW.generation AND access_revision = NEW.access_revision
            )
            BEGIN SELECT RAISE(ABORT, 'access snapshot insert conflict'); END
            """,
            """
            CREATE TRIGGER index_directory_work_insert_conflict_guard
            BEFORE INSERT ON index_directory_work
            WHEN EXISTS(SELECT 1 FROM index_directory_work WHERE work_id = NEW.work_id) OR
                EXISTS(
                    SELECT 1 FROM index_directory_work WHERE session_id = NEW.session_id
                    AND generation = NEW.generation AND directory_key = NEW.directory_key
                )
            BEGIN SELECT RAISE(ABORT, 'directory work insert conflict'); END
            """,
            """
            CREATE TRIGGER index_directory_work_identity_immutable
            BEFORE UPDATE OF work_id, session_id, generation, provider_id, source_id,
                directory_key, root_directory_key, required_traversal ON index_directory_work
            WHEN OLD.work_id IS NOT NEW.work_id OR OLD.session_id IS NOT NEW.session_id OR
                OLD.generation IS NOT NEW.generation OR OLD.provider_id IS NOT NEW.provider_id OR
                OLD.source_id IS NOT NEW.source_id OR OLD.directory_key IS NOT NEW.directory_key OR
                OLD.root_directory_key IS NOT NEW.root_directory_key OR
                OLD.required_traversal IS NOT NEW.required_traversal
            BEGIN SELECT RAISE(ABORT, 'required work identity is immutable'); END
            """,
            """
            CREATE TRIGGER index_directory_work_immutable_delete
            BEFORE DELETE ON index_directory_work
            BEGIN SELECT RAISE(ABORT, 'required work history is append-only'); END
            """,
            """
            CREATE TRIGGER index_directory_discoveries_insert_conflict_guard
            BEFORE INSERT ON index_directory_discoveries
            WHEN EXISTS(SELECT 1 FROM index_directory_discoveries WHERE discovery_id = NEW.discovery_id) OR
                EXISTS(
                    SELECT 1 FROM index_directory_discoveries WHERE session_id = NEW.session_id
                    AND generation = NEW.generation AND discovery_ordinal = NEW.discovery_ordinal
                )
            BEGIN SELECT RAISE(ABORT, 'discovery insert conflict'); END
            """,
            """
            CREATE TRIGGER index_directory_edge_events_insert_conflict_guard
            BEFORE INSERT ON index_directory_edge_events
            WHEN EXISTS(SELECT 1 FROM index_directory_edge_events WHERE event_id = NEW.event_id) OR
                EXISTS(
                    SELECT 1 FROM index_directory_edge_events WHERE discovery_id = NEW.discovery_id
                    AND event_key = NEW.event_key
                ) OR EXISTS(
                    SELECT 1 FROM index_directory_edge_events WHERE session_id = NEW.session_id
                    AND generation = NEW.generation AND discovery_id = NEW.discovery_id
                    AND event_ordinal = NEW.event_ordinal
                )
            BEGIN SELECT RAISE(ABORT, 'discovery event insert conflict'); END
            """,
            """
            CREATE TRIGGER index_directory_discoveries_immutable_update
            BEFORE UPDATE ON index_directory_discoveries
            BEGIN SELECT RAISE(ABORT, 'discovery history is append-only'); END
            """,
            """
            CREATE TRIGGER index_directory_discoveries_immutable_delete
            BEFORE DELETE ON index_directory_discoveries
            BEGIN SELECT RAISE(ABORT, 'discovery history is append-only'); END
            """,
            """
            CREATE TRIGGER index_directory_edge_events_immutable_update
            BEFORE UPDATE ON index_directory_edge_events
            BEGIN SELECT RAISE(ABORT, 'discovery events are append-only'); END
            """,
            """
            CREATE TRIGGER index_directory_edge_events_immutable_delete
            BEFORE DELETE ON index_directory_edge_events
            BEGIN SELECT RAISE(ABORT, 'discovery events are append-only'); END
            """,
            """
            CREATE TRIGGER index_page_attempts_insert_conflict_guard
            BEFORE INSERT ON index_page_attempts
            WHEN EXISTS(SELECT 1 FROM index_page_attempts WHERE attempt_id = NEW.attempt_id) OR
                (NEW.state = 'COMMITTED' AND EXISTS(
                    SELECT 1 FROM index_page_attempts WHERE session_id = NEW.session_id
                    AND generation = NEW.generation AND work_id = NEW.work_id
                    AND enumeration_id = NEW.enumeration_id AND page_index = NEW.page_index
                    AND state = 'COMMITTED'
                ))
            BEGIN SELECT RAISE(ABORT, 'page attempt insert conflict'); END
            """,
            """
            CREATE TRIGGER index_page_commits_attempt_binding_guard
            BEFORE INSERT ON index_page_commits
            WHEN NEW.attempt_id IS NOT NULL AND NOT EXISTS(
                SELECT 1 FROM index_page_attempts a
                WHERE a.attempt_id = NEW.attempt_id
                AND a.session_id = NEW.session_id
                AND a.generation = NEW.generation
                AND a.work_id = NEW.work_id
                AND a.directory_key = NEW.directory_key
                AND a.enumeration_id = NEW.enumeration_id
                AND a.page_index = NEW.page_index
                AND a.input_token IS NEW.page_token
                AND a.input_token_version = NEW.token_version
                AND a.page_size = NEW.page_size
                AND a.payload_hash = NEW.payload_hash
                AND a.canonical_serialization_version = NEW.canonical_serialization_version
                AND a.session_fencing_token = NEW.session_fencing_token
                AND a.claim_fencing_token = NEW.claim_fencing_token
                AND a.access_revision = NEW.access_revision
            )
            BEGIN SELECT RAISE(ABORT, 'page commit attempt mismatch'); END
            """,
            """
            CREATE TRIGGER index_page_commits_insert_conflict_guard
            BEFORE INSERT ON index_page_commits
            WHEN EXISTS(SELECT 1 FROM index_page_commits WHERE commit_id = NEW.commit_id) OR
                (NEW.attempt_id IS NULL AND EXISTS(
                    SELECT 1 FROM index_page_commits WHERE session_id = NEW.session_id
                    AND directory_key = NEW.directory_key AND page_index = NEW.page_index
                    AND attempt_id IS NULL
                )) OR (NEW.attempt_id IS NOT NULL AND EXISTS(
                    SELECT 1 FROM index_page_commits WHERE session_id = NEW.session_id
                    AND generation = NEW.generation AND work_id = NEW.work_id
                    AND enumeration_id = NEW.enumeration_id AND page_index = NEW.page_index
                    AND attempt_id IS NOT NULL
                ))
            BEGIN SELECT RAISE(ABORT, 'page commit insert conflict'); END
            """,
            """
            CREATE TRIGGER index_observations_insert_conflict_guard
            BEFORE INSERT ON index_observations
            WHEN EXISTS(SELECT 1 FROM index_observations WHERE observation_id = NEW.observation_id) OR
                (NEW.attempt_id IS NULL AND EXISTS(
                    SELECT 1 FROM index_observations WHERE session_id = NEW.session_id
                    AND directory_key = NEW.directory_key AND page_index = NEW.page_index
                    AND row_index = NEW.row_index AND attempt_id IS NULL
                )) OR (NEW.attempt_id IS NOT NULL AND EXISTS(
                    SELECT 1 FROM index_observations WHERE attempt_id = NEW.attempt_id
                    AND row_index = NEW.row_index
                ))
            BEGIN SELECT RAISE(ABORT, 'observation insert conflict'); END
            """,
            """
            CREATE TRIGGER index_page_attempts_identity_immutable
            BEFORE UPDATE OF attempt_id, session_id, generation, work_id, directory_key, enumeration_id,
                page_index, input_token, input_token_version, page_size, payload_hash,
                canonical_serialization_version, session_fencing_token, claim_fencing_token,
                access_revision ON index_page_attempts
            WHEN OLD.attempt_id IS NOT NEW.attempt_id OR
                OLD.session_id IS NOT NEW.session_id OR OLD.generation IS NOT NEW.generation OR
                OLD.work_id IS NOT NEW.work_id OR OLD.directory_key IS NOT NEW.directory_key OR
                OLD.enumeration_id IS NOT NEW.enumeration_id OR OLD.page_index IS NOT NEW.page_index OR
                OLD.input_token IS NOT NEW.input_token OR
                OLD.input_token_version IS NOT NEW.input_token_version OR
                OLD.page_size IS NOT NEW.page_size OR OLD.payload_hash IS NOT NEW.payload_hash OR
                OLD.canonical_serialization_version IS NOT NEW.canonical_serialization_version OR
                OLD.session_fencing_token IS NOT NEW.session_fencing_token OR
                OLD.claim_fencing_token IS NOT NEW.claim_fencing_token OR
                OLD.access_revision IS NOT NEW.access_revision
            BEGIN SELECT RAISE(ABORT, 'page attempt identity is immutable'); END
            """,
            """
            CREATE TRIGGER index_page_attempts_committed_immutable
            BEFORE UPDATE ON index_page_attempts
            WHEN OLD.state = 'COMMITTED'
            BEGIN SELECT RAISE(ABORT, 'committed attempt is immutable'); END
            """,
            """
            CREATE TRIGGER index_page_attempts_immutable_delete
            BEFORE DELETE ON index_page_attempts
            BEGIN SELECT RAISE(ABORT, 'page attempts are append-only'); END
            """,
            """
            CREATE TRIGGER index_page_commits_immutable_update
            BEFORE UPDATE ON index_page_commits
            BEGIN SELECT RAISE(ABORT, 'page commits are append-only'); END
            """,
            """
            CREATE TRIGGER index_page_commits_immutable_delete
            BEFORE DELETE ON index_page_commits
            BEGIN SELECT RAISE(ABORT, 'page commits are append-only'); END
            """,
            """
            CREATE TRIGGER index_observations_immutable_update
            BEFORE UPDATE ON index_observations
            BEGIN SELECT RAISE(ABORT, 'observations are append-only'); END
            """,
            """
            CREATE TRIGGER index_observations_immutable_delete
            BEFORE DELETE ON index_observations
            BEGIN SELECT RAISE(ABORT, 'observations are append-only'); END
            """,
            """
            CREATE TRIGGER index_session_access_snapshots_immutable_update
            BEFORE UPDATE ON index_session_access_snapshots
            BEGIN SELECT RAISE(ABORT, 'access snapshots are append-only'); END
            """,
            """
            CREATE TRIGGER index_session_access_snapshots_immutable_delete
            BEFORE DELETE ON index_session_access_snapshots
            BEGIN SELECT RAISE(ABORT, 'access snapshots are append-only'); END
            """,
        )

        val SCHEMA5_DDL_STATEMENTS = listOf(
            "ALTER TABLE index_sessions ADD COLUMN reconciliation_proof_id TEXT",
            "ALTER TABLE index_sessions ADD COLUMN legacy_reconciliation_result TEXT",
            "ALTER TABLE indexed_files ADD COLUMN reconciliation_proof_id TEXT",
            "ALTER TABLE index_identity_conflicts ADD COLUMN acknowledgment_proof_id TEXT",
            "ALTER TABLE index_directory_work ADD COLUMN directory_schema_version INTEGER",
            "ALTER TABLE index_page_attempts ADD COLUMN directory_identity_kind TEXT",
            "ALTER TABLE index_page_attempts ADD COLUMN provider_directory_id TEXT",
            "ALTER TABLE index_page_attempts ADD COLUMN volume_id TEXT",
            "ALTER TABLE index_page_attempts ADD COLUMN directory_schema_version INTEGER",
            "ALTER TABLE index_page_commits ADD COLUMN directory_identity_kind TEXT",
            "ALTER TABLE index_page_commits ADD COLUMN provider_directory_id TEXT",
            "ALTER TABLE index_page_commits ADD COLUMN volume_id TEXT",
            "ALTER TABLE index_page_commits ADD COLUMN directory_schema_version INTEGER",
            """
            CREATE TABLE index_reconciliation_runs (
                proof_id TEXT PRIMARY KEY,
                session_id TEXT NOT NULL,
                generation INTEGER NOT NULL,
                proof_version INTEGER NOT NULL,
                original_session_fencing_token INTEGER NOT NULL,
                original_owner_id TEXT NOT NULL,
                terminal_session_fencing_token INTEGER NOT NULL,
                terminal_runtime_fencing_token INTEGER NOT NULL,
                access_revision INTEGER NOT NULL,
                root_directory_key TEXT NOT NULL,
                requested_scope TEXT NOT NULL,
                result TEXT NOT NULL,
                created_at_epoch_millis INTEGER NOT NULL,
                UNIQUE (session_id, generation)
            )
            """,
            """
            CREATE TABLE index_conflict_acknowledgments (
                proof_id TEXT PRIMARY KEY,
                conflict_id TEXT NOT NULL UNIQUE,
                session_id TEXT NOT NULL,
                generation INTEGER NOT NULL,
                owner_id TEXT NOT NULL,
                session_fencing_token INTEGER NOT NULL,
                access_revision INTEGER NOT NULL,
                proof_version INTEGER NOT NULL,
                created_at_epoch_millis INTEGER NOT NULL
            )
            """,
            """
CREATE VIEW IF NOT EXISTS index_reconciliation_valid_work_round2 AS
SELECT w.session_id, w.generation, w.work_id
FROM index_directory_work w
JOIN index_sessions s ON s.session_id = w.session_id AND s.generation = w.generation
JOIN index_session_roots r ON r.session_id = w.session_id AND r.generation = w.generation
JOIN index_session_access p ON p.session_id = w.session_id AND p.generation = w.generation
JOIN index_session_access_snapshots snap ON snap.session_id = p.session_id
    AND snap.generation = p.generation AND snap.access_revision = p.access_revision
WHERE w.required_traversal = 1 AND s.state = 'RUNNING'
AND p.access_revision = (SELECT MAX(latest.access_revision) FROM index_session_access_snapshots latest
    WHERE latest.session_id = p.session_id AND latest.generation = p.generation)
AND snap.access_state = 'ACCESSIBLE' AND snap.coverage_granted = 1
AND snap.coverage_root_directory_key = r.root_directory_key
AND snap.coverage_requested_scope = r.requested_access_scope
AND r.requested_access_scope = s.access_scope
AND w.execution_state = 'COMPLETED' AND w.terminal_outcome = 'COMPLETED'
AND w.terminal_enumeration_id = w.enumeration_id
AND w.terminal_page_index = w.last_committed_page_index AND w.terminal_page_index >= 0
AND w.consistency_class = 'SNAPSHOT_GUARANTEED' AND w.reconciliation_eligible = 1
AND w.scope_proven = 1 AND w.resource_limit_stop = 0 AND w.failure_fatal = 0
AND w.access_block_reason = 'NONE' AND w.access_revision = p.access_revision
AND w.provider_id = s.provider_id AND w.source_id = s.source_id
AND w.directory_key = r.root_directory_key AND w.root_directory_key = r.root_directory_key
AND w.directory_identity_kind = r.root_identity_kind
AND w.provider_directory_id IS r.provider_directory_id AND w.volume_id IS r.volume_id
AND w.directory_schema_version = r.directory_schema_version
AND EXISTS (
    SELECT 1 FROM index_page_commits terminal
    WHERE terminal.session_id = w.session_id AND terminal.generation = w.generation
    AND terminal.work_id = w.work_id AND terminal.enumeration_id = w.enumeration_id
    AND terminal.page_index = w.terminal_page_index AND terminal.next_page_token IS NULL)
AND (SELECT COUNT(*) FROM index_page_commits c
    WHERE c.session_id = w.session_id AND c.generation = w.generation
    AND c.work_id = w.work_id AND c.enumeration_id = w.enumeration_id) = w.terminal_page_index + 1
AND EXISTS (
    SELECT 1 FROM index_page_commits first_page
    WHERE first_page.session_id = w.session_id AND first_page.generation = w.generation
    AND first_page.work_id = w.work_id AND first_page.enumeration_id = w.enumeration_id
    AND first_page.page_index = 0)
AND NOT EXISTS (
    SELECT 1 FROM index_page_commits c
    LEFT JOIN index_page_attempts a ON a.attempt_id = c.attempt_id
    WHERE c.session_id = w.session_id AND c.generation = w.generation
    AND c.work_id = w.work_id AND c.enumeration_id = w.enumeration_id AND (
        c.directory_key IS NOT w.directory_key OR
        c.canonical_serialization_version IS NOT 2 OR
        a.attempt_id IS NULL OR a.state IS NOT 'COMMITTED' OR
        a.canonical_serialization_version IS NOT 2 OR
        a.session_id IS NOT c.session_id OR a.generation IS NOT c.generation OR
        a.work_id IS NOT c.work_id OR a.directory_key IS NOT c.directory_key OR
        a.enumeration_id IS NOT c.enumeration_id OR a.page_index IS NOT c.page_index OR
        a.input_token IS NOT c.input_token OR c.input_token IS NOT c.page_token OR
        a.input_token_version IS NOT c.token_version OR a.page_size IS NOT c.page_size OR
        a.payload_hash IS NOT c.payload_hash OR
        a.canonical_serialization_version IS NOT c.canonical_serialization_version OR
        a.session_fencing_token IS NOT c.session_fencing_token OR
        a.claim_fencing_token IS NOT c.claim_fencing_token OR
        a.access_revision IS NOT c.access_revision OR
        c.directory_identity_kind IS NOT w.directory_identity_kind OR
        c.provider_directory_id IS NOT w.provider_directory_id OR
        c.volume_id IS NOT w.volume_id OR c.directory_schema_version IS NOT w.directory_schema_version OR
        a.directory_identity_kind IS NOT c.directory_identity_kind OR
        a.provider_directory_id IS NOT c.provider_directory_id OR
        a.volume_id IS NOT c.volume_id OR a.directory_schema_version IS NOT c.directory_schema_version OR
        c.access_revision IS NOT w.access_revision OR c.session_fencing_token IS NOT s.fencing_token OR
        c.session_fencing_token IS NULL OR c.claim_fencing_token IS NULL OR c.access_revision IS NULL OR
        c.session_fencing_token <= 0 OR c.claim_fencing_token <= 0 OR c.access_revision <= 0 OR
        c.token_version <= 0 OR c.page_size <= 0))
AND NOT EXISTS (
    SELECT 1 FROM index_page_commits c
    WHERE c.session_id = w.session_id AND c.generation = w.generation
    AND c.work_id = w.work_id AND c.enumeration_id = w.enumeration_id AND (
        c.page_index < 0 OR
        (c.page_index = 0 AND c.page_token IS NOT NULL) OR
        (c.page_index > 0 AND (
            c.page_token IS NULL OR NOT EXISTS (
                SELECT 1 FROM index_page_commits prev
                WHERE prev.session_id = c.session_id AND prev.generation = c.generation
                AND prev.work_id = c.work_id AND prev.enumeration_id = c.enumeration_id
                AND prev.page_index = c.page_index - 1
                AND prev.next_page_token IS NOT NULL AND prev.next_page_token IS c.page_token))) OR
        (c.page_index = w.terminal_page_index AND c.next_page_token IS NOT NULL) OR
        c.token_version IS NOT (
            SELECT first_page.token_version FROM index_page_commits first_page
            WHERE first_page.session_id = w.session_id AND first_page.generation = w.generation
            AND first_page.work_id = w.work_id AND first_page.enumeration_id = w.enumeration_id
            AND first_page.page_index = 0) OR
        c.page_size IS NOT (
            SELECT first_page.page_size FROM index_page_commits first_page
            WHERE first_page.session_id = w.session_id AND first_page.generation = w.generation
            AND first_page.work_id = w.work_id AND first_page.enumeration_id = w.enumeration_id
            AND first_page.page_index = 0)))
            """,
            """
CREATE VIEW IF NOT EXISTS index_reconciliation_eligibility_round2 AS
SELECT s.session_id, s.generation
FROM index_sessions s
JOIN index_session_roots r ON r.session_id = s.session_id AND r.generation = s.generation
JOIN index_session_access p ON p.session_id = s.session_id AND p.generation = s.generation
JOIN index_session_access_snapshots snap ON snap.session_id = p.session_id
    AND snap.generation = p.generation AND snap.access_revision = p.access_revision
WHERE s.state = 'RUNNING'
AND p.access_revision = (SELECT MAX(latest.access_revision) FROM index_session_access_snapshots latest
    WHERE latest.session_id = p.session_id AND latest.generation = p.generation)
AND snap.access_state = 'ACCESSIBLE' AND snap.coverage_granted = 1
AND snap.coverage_root_directory_key = r.root_directory_key
AND snap.coverage_requested_scope = r.requested_access_scope
AND r.requested_access_scope = s.access_scope
AND EXISTS (
    SELECT 1 FROM index_directory_work root_work
    JOIN index_reconciliation_valid_work_round2 valid ON valid.work_id = root_work.work_id
        AND valid.session_id = root_work.session_id AND valid.generation = root_work.generation
    WHERE root_work.session_id = s.session_id AND root_work.generation = s.generation
    AND root_work.required_traversal = 1 AND root_work.directory_key = r.root_directory_key)
AND NOT EXISTS (
    SELECT 1 FROM index_directory_work w
    WHERE w.session_id = s.session_id AND w.generation = s.generation AND w.required_traversal = 1
    AND NOT EXISTS (
        SELECT 1 FROM index_reconciliation_valid_work_round2 valid
        WHERE valid.work_id = w.work_id AND valid.session_id = w.session_id AND valid.generation = w.generation))
AND NOT EXISTS (
    SELECT 1 FROM index_page_attempts a
    WHERE a.session_id = s.session_id AND a.generation = s.generation
    AND a.state NOT IN ('COMMITTED', 'SUPERSEDED'))
AND NOT EXISTS (
    SELECT 1 FROM index_identity_conflicts c
    WHERE c.session_id = s.session_id AND c.generation = s.generation AND c.state = 'OPEN' AND (
        (c.provider_id = s.provider_id AND c.source_id = s.source_id) OR
        (c.incoming_provider_id = s.provider_id AND c.incoming_source_id = s.source_id)))
AND NOT EXISTS (
    SELECT 1 FROM directory_index_states d
    LEFT JOIN index_directory_work w ON w.session_id = d.session_id AND w.generation = d.generation
        AND w.directory_key = d.directory_key
    WHERE d.session_id = s.session_id AND d.generation = s.generation AND (
        w.work_id IS NULL OR w.required_traversal IS NOT 1 OR
        d.state IS NOT 'FULLY_SCANNED' OR d.enumeration_quality IS NOT 'COMPLETE_FLOW'))
AND (SELECT COUNT(*) FROM directory_index_states d
    WHERE d.session_id = s.session_id AND d.generation = s.generation) =
    (SELECT COUNT(*) FROM index_directory_work w
    WHERE w.session_id = s.session_id AND w.generation = s.generation AND w.required_traversal = 1)
AND NOT EXISTS (
    SELECT 1 FROM index_directory_discoveries d
    WHERE d.session_id = s.session_id AND d.generation = s.generation AND (
        d.parent_work_id IS NULL OR d.child_work_id IS NULL OR
        d.parent_directory_key IS NULL OR d.child_directory_key IS NULL OR
        NOT EXISTS (
            SELECT 1 FROM index_directory_edge_events e
            WHERE e.discovery_id = d.discovery_id AND e.session_id = d.session_id
            AND e.generation = d.generation AND e.coverage_reducing = 0
            AND e.disposition IN ('RESOLVED', 'RETRY_SUCCEEDED')
            AND e.event_ordinal = (
                SELECT MAX(latest.event_ordinal) FROM index_directory_edge_events latest
                WHERE latest.discovery_id = d.discovery_id AND latest.session_id = d.session_id
                AND latest.generation = d.generation)) OR
        NOT EXISTS (
            SELECT 1 FROM index_directory_work parent
            JOIN index_directory_work child ON child.work_id = d.child_work_id
                AND child.session_id = d.session_id AND child.generation = d.generation
            WHERE parent.work_id = d.parent_work_id AND parent.session_id = d.session_id
            AND parent.generation = d.generation AND parent.directory_key = d.parent_directory_key
            AND child.directory_key = d.child_directory_key
            AND parent.provider_id = s.provider_id AND parent.source_id = s.source_id
            AND child.provider_id = s.provider_id AND child.source_id = s.source_id
            AND parent.required_traversal = 1 AND child.required_traversal = 1
            AND parent.scope_proven = 1 AND child.scope_proven = 1
            AND parent.root_directory_key = r.root_directory_key
            AND child.root_directory_key = r.root_directory_key
            AND EXISTS (
                SELECT 1 FROM index_reconciliation_valid_work_round2 valid_parent
                WHERE valid_parent.work_id = parent.work_id AND valid_parent.session_id = parent.session_id
                AND valid_parent.generation = parent.generation)
            AND EXISTS (
                SELECT 1 FROM index_reconciliation_valid_work_round2 valid_child
                WHERE valid_child.work_id = child.work_id AND valid_child.session_id = child.session_id
                AND valid_child.generation = child.generation))))
AND NOT EXISTS (
    SELECT 1 FROM (
        SELECT session_id, generation, discovery_ordinal FROM index_directory_discoveries
        GROUP BY session_id, generation, discovery_ordinal HAVING COUNT(*) > 1))
AND NOT EXISTS (
    SELECT 1 FROM (
        SELECT session_id, generation, discovery_id, event_ordinal FROM index_directory_edge_events
        GROUP BY session_id, generation, discovery_id, event_ordinal HAVING COUNT(*) > 1))
AND NOT EXISTS (
    SELECT 1 FROM (
        SELECT discovery_id, event_key FROM index_directory_edge_events
        GROUP BY discovery_id, event_key HAVING COUNT(*) > 1))
AND NOT EXISTS (
    SELECT 1 FROM index_directory_edge_events e
    LEFT JOIN index_directory_discoveries d ON d.discovery_id = e.discovery_id
        AND d.session_id = e.session_id AND d.generation = e.generation
    WHERE d.discovery_id IS NULL)
            """,
        )

        val SCHEMA5_TRIGGER_STATEMENTS = listOf(
            """
            CREATE TRIGGER directory_index_states_insert_conflict_guard
            BEFORE INSERT ON directory_index_states
            WHEN EXISTS(
                SELECT 1 FROM directory_index_states
                WHERE provider_id = NEW.provider_id AND source_id = NEW.source_id
                AND directory_key = NEW.directory_key
            )
            BEGIN SELECT RAISE(ABORT, 'directory state insert conflict'); END
            """,
            """
            CREATE TRIGGER storage_sources_insert_conflict_guard
            BEFORE INSERT ON storage_sources
            WHEN EXISTS(
                SELECT 1 FROM storage_sources
                WHERE provider_id = NEW.provider_id AND source_id = NEW.source_id
            )
            BEGIN SELECT RAISE(ABORT, 'storage source insert conflict'); END
            """,
            """
            CREATE TRIGGER indexed_files_update_conflict_guard
            BEFORE UPDATE ON indexed_files
            WHEN EXISTS(
                SELECT 1 FROM indexed_files other
                WHERE other.rowid != OLD.rowid AND (
                    other.record_id = NEW.record_id OR
                    (NEW.provider_identity_key IS NOT NULL AND
                        other.provider_id = NEW.provider_id AND other.source_id = NEW.source_id AND
                        other.provider_identity_key = NEW.provider_identity_key))
            )
            BEGIN SELECT RAISE(ABORT, 'indexed file update conflict'); END
            """,
            """
            CREATE TRIGGER indexed_files_identity_immutable
            BEFORE UPDATE OF record_id, provider_id, source_id, identity_schema_version,
                identity_kind, provider_document_id, volume_id, provider_identity_key ON indexed_files
            WHEN OLD.record_id IS NOT NEW.record_id OR OLD.provider_id IS NOT NEW.provider_id OR
                OLD.source_id IS NOT NEW.source_id OR
                OLD.identity_schema_version IS NOT NEW.identity_schema_version OR
                OLD.identity_kind IS NOT NEW.identity_kind OR
                OLD.provider_document_id IS NOT NEW.provider_document_id OR
                OLD.volume_id IS NOT NEW.volume_id OR
                OLD.provider_identity_key IS NOT NEW.provider_identity_key
            BEGIN SELECT RAISE(ABORT, 'indexed file identity is immutable'); END
            """,
            """
            CREATE TRIGGER directory_index_states_update_conflict_guard
            BEFORE UPDATE ON directory_index_states
            WHEN EXISTS(
                SELECT 1 FROM directory_index_states other
                WHERE other.rowid != OLD.rowid AND other.provider_id = NEW.provider_id
                AND other.source_id = NEW.source_id AND other.directory_key = NEW.directory_key
            )
            BEGIN SELECT RAISE(ABORT, 'directory state update conflict'); END
            """,
            """
            CREATE TRIGGER directory_index_states_identity_immutable
            BEFORE UPDATE OF provider_id, source_id, directory_key ON directory_index_states
            WHEN OLD.provider_id IS NOT NEW.provider_id OR OLD.source_id IS NOT NEW.source_id OR
                OLD.directory_key IS NOT NEW.directory_key
            BEGIN SELECT RAISE(ABORT, 'directory state identity is immutable'); END
            """,
            """
            CREATE TRIGGER storage_sources_identity_immutable
            BEFORE UPDATE OF provider_id, source_id ON storage_sources
            WHEN OLD.provider_id IS NOT NEW.provider_id OR OLD.source_id IS NOT NEW.source_id
            BEGIN SELECT RAISE(ABORT, 'storage source identity is immutable'); END
            """,
            """
            CREATE TRIGGER index_source_runtime_identity_immutable
            BEFORE UPDATE OF provider_id, source_id ON index_source_runtime
            WHEN OLD.provider_id IS NOT NEW.provider_id OR OLD.source_id IS NOT NEW.source_id
            BEGIN SELECT RAISE(ABORT, 'runtime source identity is immutable'); END
            """,
            """
            CREATE TRIGGER index_session_access_insert_guard
            BEFORE INSERT ON index_session_access
            WHEN NEW.access_revision != 1 OR
                (SELECT MAX(s.access_revision) FROM index_session_access_snapshots s
                WHERE s.session_id = NEW.session_id AND s.generation = NEW.generation) != 1 OR NOT EXISTS(
                SELECT 1 FROM index_session_access_snapshots s
                WHERE s.session_id = NEW.session_id
                AND s.generation = NEW.generation
                AND s.access_revision = NEW.access_revision
            )
            BEGIN SELECT RAISE(ABORT, 'invalid initial access pointer'); END
            """,
            """
            CREATE TRIGGER index_session_access_pointer_update_guard
            BEFORE UPDATE ON index_session_access
            WHEN NEW.session_id IS NOT OLD.session_id OR
                NEW.generation IS NOT OLD.generation OR
                NEW.access_revision != (OLD.access_revision + 1) OR
                NEW.access_revision != (SELECT MAX(s.access_revision) FROM index_session_access_snapshots s
                    WHERE s.session_id = NEW.session_id AND s.generation = NEW.generation) OR NOT EXISTS(
                    SELECT 1 FROM index_session_access_snapshots s
                    WHERE s.session_id = NEW.session_id
                    AND s.generation = NEW.generation
                    AND s.access_revision = NEW.access_revision
                )
            BEGIN SELECT RAISE(ABORT, 'invalid access pointer revision'); END
            """,
            """
            CREATE TRIGGER index_session_access_snapshots_sequence_guard
            BEFORE INSERT ON index_session_access_snapshots
            WHEN NEW.access_revision != (
                SELECT COALESCE(MAX(previous.access_revision), 0) + 1
                FROM index_session_access_snapshots previous
                WHERE previous.session_id = NEW.session_id
                AND previous.generation = NEW.generation
            ) OR NEW.access_revision != COALESCE((
                SELECT p.access_revision FROM index_session_access p
                WHERE p.session_id = NEW.session_id AND p.generation = NEW.generation
            ), 0) + 1
            BEGIN SELECT RAISE(ABORT, 'non-sequential access snapshot'); END
            """,
            """
            CREATE TRIGGER index_session_access_snapshots_scope_guard
            BEFORE INSERT ON index_session_access_snapshots
            WHEN NOT EXISTS(
                SELECT 1 FROM index_session_roots r
                JOIN index_sessions s ON s.session_id = r.session_id AND s.generation = r.generation
                WHERE r.session_id = NEW.session_id
                AND r.generation = NEW.generation
                AND NEW.coverage_root_directory_key IS r.root_directory_key
                AND NEW.coverage_requested_scope = r.requested_access_scope
                AND NEW.coverage_requested_scope = s.access_scope
            )
            BEGIN SELECT RAISE(ABORT, 'access snapshot exceeds requested scope'); END
            """,
            """
            CREATE TRIGGER index_directory_discoveries_work_binding_guard
            BEFORE INSERT ON index_directory_discoveries
            WHEN (NEW.parent_work_id IS NOT NULL AND NOT EXISTS(
                SELECT 1 FROM index_directory_work w WHERE w.work_id = NEW.parent_work_id
                AND w.session_id = NEW.session_id AND w.generation = NEW.generation
                AND w.directory_key = NEW.parent_directory_key)) OR
                (NEW.child_work_id IS NOT NULL AND NOT EXISTS(
                    SELECT 1 FROM index_directory_work w WHERE w.work_id = NEW.child_work_id
                    AND w.session_id = NEW.session_id AND w.generation = NEW.generation
                    AND w.directory_key = NEW.child_directory_key))
            BEGIN SELECT RAISE(ABORT, 'discovery work mismatch'); END
            """,
            """
            CREATE TRIGGER index_directory_edge_events_session_binding_guard
            BEFORE INSERT ON index_directory_edge_events
            WHEN NOT EXISTS(
                SELECT 1 FROM index_directory_discoveries d
                WHERE d.discovery_id = NEW.discovery_id AND d.session_id = NEW.session_id
                AND d.generation = NEW.generation)
            BEGIN SELECT RAISE(ABORT, 'discovery event session mismatch'); END
            """,
            """
            CREATE TRIGGER index_directory_work_scope_insert_guard
            BEFORE INSERT ON index_directory_work
            WHEN NEW.scope_proven = 1 AND NOT EXISTS(
                SELECT 1 FROM index_session_roots r
                JOIN index_sessions s ON s.session_id = r.session_id AND s.generation = r.generation
                WHERE r.session_id = NEW.session_id
                AND r.generation = NEW.generation
                AND r.root_directory_key = NEW.directory_key
                AND r.root_directory_key = NEW.root_directory_key
                AND r.root_identity_kind = NEW.directory_identity_kind
                AND r.provider_directory_id IS NEW.provider_directory_id
                AND r.volume_id IS NEW.volume_id
                AND r.directory_schema_version = NEW.directory_schema_version
                AND s.provider_id = NEW.provider_id
                AND s.source_id = NEW.source_id
            )
            BEGIN SELECT RAISE(ABORT, 'directory scope proof exceeds requested root'); END
            """,
            """
            CREATE TRIGGER index_directory_work_scope_update_guard
            BEFORE UPDATE OF scope_proven, directory_key, root_directory_key ON index_directory_work
            WHEN NEW.scope_proven = 1 AND NOT EXISTS(
                SELECT 1 FROM index_session_roots r
                JOIN index_sessions s ON s.session_id = r.session_id AND s.generation = r.generation
                WHERE r.session_id = NEW.session_id
                AND r.generation = NEW.generation
                AND r.root_directory_key = NEW.directory_key
                AND r.root_directory_key = NEW.root_directory_key
                AND r.root_identity_kind = NEW.directory_identity_kind
                AND r.provider_directory_id IS NEW.provider_directory_id
                AND r.volume_id IS NEW.volume_id
                AND r.directory_schema_version = NEW.directory_schema_version
                AND s.provider_id = NEW.provider_id
                AND s.source_id = NEW.source_id
            )
            BEGIN SELECT RAISE(ABORT, 'directory scope proof exceeds requested root'); END
            """,
            """
            CREATE TRIGGER indexed_files_insert_conflict_guard
            BEFORE INSERT ON indexed_files
            WHEN EXISTS(SELECT 1 FROM indexed_files WHERE record_id = NEW.record_id) OR
                (NEW.provider_identity_key IS NOT NULL AND EXISTS(
                    SELECT 1 FROM indexed_files
                    WHERE provider_id = NEW.provider_id AND source_id = NEW.source_id
                    AND provider_identity_key = NEW.provider_identity_key))
            BEGIN SELECT RAISE(ABORT, 'indexed file insert conflict'); END
            """,
            """
            CREATE TRIGGER indexed_files_immutable_delete
            BEFORE DELETE ON indexed_files
            BEGIN SELECT RAISE(ABORT, 'indexed file history is append-only'); END
            """,
            """
            CREATE TRIGGER indexed_files_stale_insert_guard
            BEFORE INSERT ON indexed_files
            WHEN NEW.lifecycle_state = 'STALE_CANDIDATE' AND NOT EXISTS(
                SELECT 1 FROM index_reconciliation_runs run
                JOIN index_sessions s ON s.reconciliation_proof_id = run.proof_id
                WHERE run.proof_id = NEW.reconciliation_proof_id
                AND run.session_id = NEW.reconciliation_session_id
                AND run.generation = NEW.reconciliation_generation
                AND run.result = 'COMPLETED' AND s.state = 'COMPLETED'
                AND s.reconciliation_proof_id = run.proof_id
                AND NEW.record_id IS NOT NULL
                AND s.provider_id = NEW.provider_id AND s.source_id = NEW.source_id
                AND EXISTS (
                    SELECT 1 FROM directory_index_states d
                    WHERE d.session_id = run.session_id AND d.generation = run.generation
                    AND d.directory_key = NEW.parent_directory_key AND d.state = 'FULLY_SCANNED')
                AND NEW.last_session_generation <= run.generation
                AND (NEW.last_session_id IS NULL OR NEW.last_session_id != run.session_id)
                AND NOT EXISTS (
                    SELECT 1 FROM index_observations o
                    WHERE o.record_id = NEW.record_id AND o.session_id = run.session_id
                    AND o.generation = run.generation))
            BEGIN SELECT RAISE(ABORT, 'stale classification requires reconciliation proof'); END
            """,
            """
            CREATE TRIGGER indexed_files_stale_update_guard
            BEFORE UPDATE OF lifecycle_state ON indexed_files
            WHEN NEW.lifecycle_state = 'STALE_CANDIDATE' AND OLD.lifecycle_state != 'STALE_CANDIDATE'
                AND NOT EXISTS(
                SELECT 1 FROM index_reconciliation_runs run
                JOIN index_sessions s ON s.reconciliation_proof_id = run.proof_id
                WHERE run.proof_id = NEW.reconciliation_proof_id
                AND run.session_id = NEW.reconciliation_session_id
                AND run.generation = NEW.reconciliation_generation
                AND run.result = 'COMPLETED' AND s.state = 'COMPLETED'
                AND s.reconciliation_proof_id = run.proof_id
                AND NEW.record_id IS NOT NULL
                AND s.provider_id = NEW.provider_id AND s.source_id = NEW.source_id
                AND EXISTS (
                    SELECT 1 FROM directory_index_states d
                    WHERE d.session_id = run.session_id AND d.generation = run.generation
                    AND d.directory_key = NEW.parent_directory_key AND d.state = 'FULLY_SCANNED')
                AND NEW.last_session_generation <= run.generation
                AND (NEW.last_session_id IS NULL OR NEW.last_session_id != run.session_id)
                AND NOT EXISTS (
                    SELECT 1 FROM index_observations o
                    WHERE o.record_id = NEW.record_id AND o.session_id = run.session_id
                    AND o.generation = run.generation))
            BEGIN SELECT RAISE(ABORT, 'stale classification requires reconciliation proof'); END
            """,
            """
            CREATE TRIGGER indexed_files_reconciliation_proof_guard
            BEFORE UPDATE OF reconciliation_proof_id, reconciliation_session_id, reconciliation_generation
            ON indexed_files
            WHEN NEW.lifecycle_state = 'STALE_CANDIDATE' AND NEW.reconciliation_proof_id IS NOT NULL
                AND NOT EXISTS(
                SELECT 1 FROM index_reconciliation_runs run
                JOIN index_sessions s ON s.reconciliation_proof_id = run.proof_id
                WHERE run.proof_id = NEW.reconciliation_proof_id
                AND run.session_id = NEW.reconciliation_session_id
                AND run.generation = NEW.reconciliation_generation
                AND run.result = 'COMPLETED' AND s.state = 'COMPLETED'
                AND s.reconciliation_proof_id = run.proof_id
                AND NEW.record_id IS NOT NULL
                AND s.provider_id = NEW.provider_id AND s.source_id = NEW.source_id
                AND EXISTS (
                    SELECT 1 FROM directory_index_states d
                    WHERE d.session_id = run.session_id AND d.generation = run.generation
                    AND d.directory_key = NEW.parent_directory_key AND d.state = 'FULLY_SCANNED')
                AND NEW.last_session_generation <= run.generation
                AND (NEW.last_session_id IS NULL OR NEW.last_session_id != run.session_id)
                AND NOT EXISTS (
                    SELECT 1 FROM index_observations o
                    WHERE o.record_id = NEW.record_id AND o.session_id = run.session_id
                    AND o.generation = run.generation))
            BEGIN SELECT RAISE(ABORT, 'invalid reconciliation proof pointer'); END
            """,
            """
            CREATE TRIGGER index_identity_conflicts_insert_conflict_guard
            BEFORE INSERT ON index_identity_conflicts
            WHEN EXISTS(
                SELECT 1 FROM index_identity_conflicts WHERE conflict_id = NEW.conflict_id
            )
            BEGIN SELECT RAISE(ABORT, 'identity conflict insert conflict'); END
            """,
            """
            CREATE TRIGGER index_identity_conflicts_identity_immutable
            BEFORE UPDATE ON index_identity_conflicts
            WHEN OLD.conflict_id IS NOT NEW.conflict_id OR
                OLD.session_id IS NOT NEW.session_id OR
                OLD.generation IS NOT NEW.generation OR
                OLD.observation_id IS NOT NEW.observation_id OR
                OLD.existing_record_id IS NOT NEW.existing_record_id OR
                OLD.provider_id IS NOT NEW.provider_id OR
                OLD.source_id IS NOT NEW.source_id OR
                OLD.incoming_provider_id IS NOT NEW.incoming_provider_id OR
                OLD.incoming_source_id IS NOT NEW.incoming_source_id OR
                OLD.incoming_identity_kind IS NOT NEW.incoming_identity_kind OR
                OLD.incoming_identity_schema_version IS NOT NEW.incoming_identity_schema_version OR
                OLD.incoming_provider_document_id IS NOT NEW.incoming_provider_document_id OR
                OLD.incoming_volume_id IS NOT NEW.incoming_volume_id OR
                OLD.incoming_location_observed_at_epoch_millis IS NOT
                    NEW.incoming_location_observed_at_epoch_millis OR
                OLD.incoming_locator_kind IS NOT NEW.incoming_locator_kind OR
                OLD.incoming_locator_provider_document_id IS NOT
                    NEW.incoming_locator_provider_document_id OR
                OLD.incoming_locator_opaque_value IS NOT NEW.incoming_locator_opaque_value OR
                OLD.reason IS NOT NEW.reason OR
                OLD.created_at_epoch_millis IS NOT NEW.created_at_epoch_millis
            BEGIN SELECT RAISE(ABORT, 'identity conflict identity is immutable'); END
            """,
            """
            CREATE TRIGGER index_identity_conflicts_state_transition_guard
            BEFORE UPDATE OF state ON index_identity_conflicts
            WHEN (OLD.state = 'OPEN' AND NEW.state NOT IN ('OPEN', 'ACKNOWLEDGED')) OR
                (OLD.state = 'ACKNOWLEDGED' AND NEW.state != 'ACKNOWLEDGED') OR
                (OLD.state NOT IN ('OPEN', 'ACKNOWLEDGED'))
            BEGIN SELECT RAISE(ABORT, 'illegal identity conflict state transition'); END
            """,
            """
            CREATE TRIGGER index_identity_conflicts_immutable_delete
            BEFORE DELETE ON index_identity_conflicts
            BEGIN SELECT RAISE(ABORT, 'identity conflict history is append-only'); END
            """,
            """
            CREATE TRIGGER index_observations_attempt_binding_guard
            BEFORE INSERT ON index_observations
            WHEN NEW.attempt_id IS NOT NULL AND NOT EXISTS(
                SELECT 1 FROM index_page_attempts a
                WHERE a.attempt_id = NEW.attempt_id
                AND a.session_id = NEW.session_id
                AND a.generation = NEW.generation
                AND a.work_id = NEW.work_id
                AND a.directory_key = NEW.directory_key
                AND a.enumeration_id = NEW.enumeration_id
                AND a.page_index = NEW.page_index
            )
            BEGIN SELECT RAISE(ABORT, 'observation attempt mismatch'); END
            """,
            """
            CREATE TRIGGER index_directory_work_directory_identity_immutable
            BEFORE UPDATE OF directory_identity_kind, provider_directory_id, volume_id,
                directory_schema_version, enumeration_id ON index_directory_work
            WHEN OLD.directory_identity_kind IS NOT NEW.directory_identity_kind OR
                OLD.provider_directory_id IS NOT NEW.provider_directory_id OR
                OLD.volume_id IS NOT NEW.volume_id OR
                OLD.directory_schema_version IS NOT NEW.directory_schema_version OR
                OLD.enumeration_id IS NOT NEW.enumeration_id
            BEGIN SELECT RAISE(ABORT, 'directory work identity is immutable'); END
            """,
            """
            CREATE TRIGGER index_page_attempts_directory_identity_immutable
            BEFORE UPDATE OF directory_identity_kind, provider_directory_id, volume_id,
                directory_schema_version ON index_page_attempts
            WHEN OLD.directory_identity_kind IS NOT NEW.directory_identity_kind OR
                OLD.provider_directory_id IS NOT NEW.provider_directory_id OR
                OLD.volume_id IS NOT NEW.volume_id OR
                OLD.directory_schema_version IS NOT NEW.directory_schema_version
            BEGIN SELECT RAISE(ABORT, 'page attempt directory identity is immutable'); END
            """,
            """
            CREATE TRIGGER index_page_attempts_work_binding_guard
            BEFORE INSERT ON index_page_attempts
            WHEN NOT EXISTS(
                SELECT 1 FROM index_directory_work w
                WHERE w.work_id = NEW.work_id
                AND w.session_id = NEW.session_id
                AND w.generation = NEW.generation
                AND w.enumeration_id = NEW.enumeration_id
                AND w.directory_key = NEW.directory_key
                AND w.directory_identity_kind = NEW.directory_identity_kind
                AND w.provider_directory_id IS NEW.provider_directory_id
                AND w.volume_id IS NEW.volume_id
                AND w.directory_schema_version = NEW.directory_schema_version
            )
            BEGIN SELECT RAISE(ABORT, 'page attempt work mismatch'); END
            """,
            """
            CREATE TRIGGER index_page_commits_work_binding_guard
            BEFORE INSERT ON index_page_commits
            WHEN NEW.attempt_id IS NOT NULL AND NOT EXISTS(
                SELECT 1 FROM index_directory_work w
                WHERE w.work_id = NEW.work_id
                AND w.session_id = NEW.session_id
                AND w.generation = NEW.generation
                AND w.enumeration_id = NEW.enumeration_id
                AND w.directory_key = NEW.directory_key
                AND w.directory_identity_kind = NEW.directory_identity_kind
                AND w.provider_directory_id IS NEW.provider_directory_id
                AND w.volume_id IS NEW.volume_id
                AND w.directory_schema_version = NEW.directory_schema_version
            )
            BEGIN SELECT RAISE(ABORT, 'page commit work mismatch'); END
            """,
            """
            CREATE TRIGGER index_page_attempts_ownership_insert_guard
            BEFORE INSERT ON index_page_attempts
            WHEN NOT EXISTS(
                SELECT 1 FROM index_directory_work w
                JOIN index_sessions s ON s.session_id = w.session_id AND s.generation = w.generation
                JOIN index_source_runtime rt ON rt.provider_id = s.provider_id
                    AND rt.source_id = s.source_id
                JOIN index_session_access p ON p.session_id = s.session_id
                    AND p.generation = s.generation
                WHERE w.work_id = NEW.work_id AND w.session_id = NEW.session_id
                AND w.generation = NEW.generation AND w.enumeration_id = NEW.enumeration_id
                AND w.directory_key = NEW.directory_key AND s.state = 'RUNNING'
                AND s.fencing_token = NEW.session_fencing_token AND s.owner_id = w.claim_owner_id
                AND w.claim_fencing_token = NEW.claim_fencing_token
                AND w.claim_lease_expires_at_epoch_millis >
                    CAST(strftime('%s', 'now') AS INTEGER) * 1000
                AND w.access_revision = NEW.access_revision
                AND rt.active_session_id = s.session_id AND rt.generation = s.generation
                AND rt.fencing_token = s.fencing_token AND p.access_revision = NEW.access_revision AND p.access_revision = (SELECT MAX(latest.access_revision) FROM index_session_access_snapshots latest WHERE latest.session_id = p.session_id AND latest.generation = p.generation)
            )
            BEGIN SELECT RAISE(ABORT, 'page attempt ownership is stale'); END
            """,
            """
            CREATE TRIGGER index_page_commits_ownership_insert_guard
            BEFORE INSERT ON index_page_commits
            WHEN NEW.attempt_id IS NOT NULL AND NOT EXISTS(
                SELECT 1 FROM index_directory_work w
                JOIN index_page_attempts a ON a.attempt_id = NEW.attempt_id
                JOIN index_sessions s ON s.session_id = w.session_id AND s.generation = w.generation
                JOIN index_source_runtime rt ON rt.provider_id = s.provider_id
                    AND rt.source_id = s.source_id
                JOIN index_session_access p ON p.session_id = s.session_id
                    AND p.generation = s.generation
                WHERE w.work_id = NEW.work_id AND w.session_id = NEW.session_id
                AND w.generation = NEW.generation AND w.enumeration_id = NEW.enumeration_id
                AND w.directory_key = NEW.directory_key AND w.active_attempt_id = NEW.attempt_id
                AND a.state = 'RECEIVED' AND a.session_fencing_token = NEW.session_fencing_token
                AND a.claim_fencing_token = NEW.claim_fencing_token
                AND a.access_revision = NEW.access_revision AND s.state = 'RUNNING'
                AND s.fencing_token = NEW.session_fencing_token AND s.owner_id = w.claim_owner_id
                AND w.claim_fencing_token = NEW.claim_fencing_token
                AND w.claim_lease_expires_at_epoch_millis >
                    CAST(strftime('%s', 'now') AS INTEGER) * 1000
                AND w.access_revision = NEW.access_revision
                AND rt.active_session_id = s.session_id AND rt.generation = s.generation
                AND rt.fencing_token = s.fencing_token AND p.access_revision = NEW.access_revision AND p.access_revision = (SELECT MAX(latest.access_revision) FROM index_session_access_snapshots latest WHERE latest.session_id = p.session_id AND latest.generation = p.generation)
            )
            BEGIN SELECT RAISE(ABORT, 'page commit ownership is stale'); END
            """,
            """
            CREATE TRIGGER index_page_commits_update_conflict_guard
            BEFORE UPDATE ON index_page_commits
            WHEN EXISTS(
                SELECT 1 FROM index_page_commits other
                WHERE other.rowid != OLD.rowid AND (
                    other.commit_id = NEW.commit_id OR other.attempt_id = NEW.attempt_id OR
                    (NEW.attempt_id IS NULL AND other.attempt_id IS NULL AND
                        other.session_id = NEW.session_id AND other.directory_key = NEW.directory_key
                        AND other.page_index = NEW.page_index) OR
                    (NEW.attempt_id IS NOT NULL AND other.attempt_id IS NOT NULL AND
                        other.session_id = NEW.session_id AND other.generation = NEW.generation
                        AND other.work_id = NEW.work_id AND other.enumeration_id = NEW.enumeration_id
                        AND other.page_index = NEW.page_index))
            )
            BEGIN SELECT RAISE(ABORT, 'page commit update conflict'); END
            """,
            """
            CREATE TRIGGER index_page_attempts_update_conflict_guard
            BEFORE UPDATE ON index_page_attempts
            WHEN EXISTS(
                SELECT 1 FROM index_page_attempts other
                WHERE other.rowid != OLD.rowid AND (
                    other.attempt_id = NEW.attempt_id OR
                    (NEW.state = 'COMMITTED' AND other.state = 'COMMITTED' AND
                        other.session_id = NEW.session_id AND
                        other.generation = NEW.generation AND
                        other.work_id = NEW.work_id AND
                        other.enumeration_id = NEW.enumeration_id AND
                        other.page_index = NEW.page_index)
                )
            )
            BEGIN SELECT RAISE(ABORT, 'page attempt update conflict'); END
            """,
            """
            CREATE TRIGGER index_sessions_update_conflict_guard
            BEFORE UPDATE ON index_sessions
            WHEN EXISTS(
                SELECT 1 FROM index_sessions other
                WHERE other.rowid != OLD.rowid AND other.session_id = NEW.session_id
            ) OR (NEW.state = 'RUNNING' AND EXISTS(
                SELECT 1 FROM index_sessions other
                WHERE other.rowid != OLD.rowid
                AND other.provider_id = NEW.provider_id
                AND other.source_id = NEW.source_id
                AND other.state = 'RUNNING'
            ))
            BEGIN SELECT RAISE(ABORT, 'session update conflict'); END
            """,
            """
            CREATE TRIGGER index_identity_conflicts_update_conflict_guard
            BEFORE UPDATE ON index_identity_conflicts
            WHEN EXISTS(
                SELECT 1 FROM index_identity_conflicts other
                WHERE other.rowid != OLD.rowid AND other.conflict_id = NEW.conflict_id
            )
            BEGIN SELECT RAISE(ABORT, 'identity conflict update conflict'); END
            """,
            """
            CREATE TRIGGER index_reconciliation_runs_insert_conflict_guard
            BEFORE INSERT ON index_reconciliation_runs
            WHEN EXISTS(SELECT 1 FROM index_reconciliation_runs WHERE proof_id = NEW.proof_id) OR
                EXISTS(
                    SELECT 1 FROM index_reconciliation_runs
                    WHERE session_id = NEW.session_id AND generation = NEW.generation
                )
            BEGIN SELECT RAISE(ABORT, 'reconciliation proof insert conflict'); END
            """,
            """
            CREATE TRIGGER index_reconciliation_runs_strict_evidence_guard
            BEFORE INSERT ON index_reconciliation_runs
            WHEN NOT EXISTS (
                SELECT 1 FROM index_reconciliation_eligibility_round2 eligible
                WHERE eligible.session_id = NEW.session_id AND eligible.generation = NEW.generation)
            BEGIN SELECT RAISE(ABORT, 'reconciliation evidence is incomplete'); END
            """,
            """
            CREATE TRIGGER index_reconciliation_runs_insert_guard
            BEFORE INSERT ON index_reconciliation_runs
            WHEN NEW.proof_version != 1 OR NEW.result != 'COMPLETED' OR
                NEW.root_directory_key IS NULL OR
                NEW.terminal_session_fencing_token <= NEW.original_session_fencing_token OR
                NEW.terminal_runtime_fencing_token != NEW.terminal_session_fencing_token OR
                NOT EXISTS(
                    SELECT 1 FROM index_sessions s
                    JOIN index_source_runtime rt ON rt.provider_id = s.provider_id
                        AND rt.source_id = s.source_id
                    JOIN index_session_access p ON p.session_id = s.session_id
                        AND p.generation = s.generation
                    JOIN index_session_access_snapshots snap ON snap.session_id = p.session_id
                        AND snap.generation = p.generation AND snap.access_revision = p.access_revision
                    JOIN index_session_roots r ON r.session_id = s.session_id
                        AND r.generation = s.generation
                    WHERE s.session_id = NEW.session_id AND s.generation = NEW.generation
                    AND s.state = 'RUNNING'
                    AND s.fencing_token = NEW.original_session_fencing_token
                    AND s.owner_id = NEW.original_owner_id
                    AND s.lease_expires_at_epoch_millis >
                        CAST(strftime('%s', 'now') AS INTEGER) * 1000
                    AND rt.active_session_id = s.session_id AND rt.generation = s.generation
                    AND rt.fencing_token = s.fencing_token
                    AND p.access_revision = NEW.access_revision AND p.access_revision = (SELECT MAX(latest.access_revision) FROM index_session_access_snapshots latest WHERE latest.session_id = p.session_id AND latest.generation = p.generation)
                    AND snap.access_state = 'ACCESSIBLE' AND snap.coverage_granted = 1
                    AND snap.coverage_root_directory_key = r.root_directory_key
                    AND snap.coverage_requested_scope = r.requested_access_scope
                    AND r.root_directory_key = NEW.root_directory_key
                    AND r.requested_access_scope = NEW.requested_scope
                    AND s.access_scope = NEW.requested_scope
                )
            BEGIN SELECT RAISE(ABORT, 'invalid reconciliation proof'); END
            """,
            """
            CREATE TRIGGER index_reconciliation_runs_immutable_update
            BEFORE UPDATE ON index_reconciliation_runs
            BEGIN SELECT RAISE(ABORT, 'reconciliation proofs are append-only'); END
            """,
            """
            CREATE TRIGGER index_reconciliation_runs_immutable_delete
            BEFORE DELETE ON index_reconciliation_runs
            BEGIN SELECT RAISE(ABORT, 'reconciliation proofs are append-only'); END
            """,
            """
            CREATE TRIGGER index_sessions_reconciliation_completion_evidence_guard
            BEFORE UPDATE OF state, reconciliation_proof_id ON index_sessions
            WHEN NEW.state = 'COMPLETED' AND NEW.reconciliation_proof_id IS NOT NULL AND NOT EXISTS (
                SELECT 1 FROM index_reconciliation_eligibility_round2 eligible
                WHERE eligible.session_id = OLD.session_id AND eligible.generation = OLD.generation)
            BEGIN SELECT RAISE(ABORT, 'reconciliation evidence is incomplete'); END
            """,
            """
            CREATE TRIGGER index_sessions_reconciliation_proof_update_guard
            BEFORE UPDATE OF reconciliation_proof_id ON index_sessions
            WHEN (OLD.reconciliation_proof_id IS NOT NULL AND
                NEW.reconciliation_proof_id IS NOT OLD.reconciliation_proof_id) OR
                (NEW.reconciliation_proof_id IS NOT NULL AND NOT EXISTS(
                    SELECT 1 FROM index_reconciliation_runs run
                    WHERE run.proof_id = NEW.reconciliation_proof_id
                    AND run.session_id = OLD.session_id AND run.generation = OLD.generation
                    AND run.proof_version = 1 AND run.result = 'COMPLETED'
                    AND run.terminal_session_fencing_token = NEW.fencing_token
                    AND run.terminal_runtime_fencing_token = NEW.fencing_token
                    AND NEW.state = 'COMPLETED'
                ))
            BEGIN SELECT RAISE(ABORT, 'invalid reconciliation proof pointer'); END
            """,
            """
            CREATE TRIGGER index_source_runtime_reconciliation_proof_guard
            BEFORE UPDATE OF fencing_token ON index_source_runtime
            WHEN EXISTS(
                SELECT 1 FROM index_sessions old_session
                WHERE old_session.provider_id = OLD.provider_id
                AND old_session.source_id = OLD.source_id
                AND old_session.session_id = OLD.active_session_id
                AND old_session.generation = OLD.generation
                AND old_session.reconciliation_proof_id IS NOT NULL
            ) AND NOT EXISTS(
                SELECT 1 FROM index_reconciliation_runs run
                JOIN index_sessions s ON s.reconciliation_proof_id = run.proof_id
                WHERE s.provider_id = OLD.provider_id AND s.source_id = OLD.source_id
                AND run.session_id = OLD.active_session_id AND run.generation = OLD.generation
                AND run.terminal_runtime_fencing_token = NEW.fencing_token
                AND run.terminal_session_fencing_token = NEW.fencing_token
            ) AND NOT (
                OLD.active_session_id IS NOT NULL AND NEW.fencing_token > OLD.fencing_token AND
                (NEW.active_session_id IS NOT OLD.active_session_id OR NEW.generation != OLD.generation) AND
                EXISTS(
                    SELECT 1 FROM index_sessions old_session
                    WHERE old_session.provider_id = OLD.provider_id
                    AND old_session.source_id = OLD.source_id
                    AND old_session.session_id = OLD.active_session_id
                    AND old_session.generation = OLD.generation
                    AND old_session.state = 'COMPLETED'
                    AND old_session.reconciliation_proof_id IS NOT NULL
                ) AND EXISTS(
                    SELECT 1 FROM index_sessions new_session
                    WHERE new_session.provider_id = OLD.provider_id
                    AND new_session.source_id = OLD.source_id
                    AND new_session.session_id = NEW.active_session_id
                    AND new_session.generation = NEW.generation
                    AND new_session.state = 'RUNNING'
                    AND new_session.fencing_token = NEW.fencing_token
                )
            )
            BEGIN SELECT RAISE(ABORT, 'invalid runtime reconciliation fence'); END
            """,
            """
            CREATE TRIGGER index_conflict_acknowledgments_insert_conflict_guard
            BEFORE INSERT ON index_conflict_acknowledgments
            WHEN EXISTS(SELECT 1 FROM index_conflict_acknowledgments WHERE proof_id = NEW.proof_id) OR
                EXISTS(SELECT 1 FROM index_conflict_acknowledgments WHERE conflict_id = NEW.conflict_id)
            BEGIN SELECT RAISE(ABORT, 'conflict acknowledgment insert conflict'); END
            """,
            """
            CREATE TRIGGER index_conflict_acknowledgments_insert_guard
            BEFORE INSERT ON index_conflict_acknowledgments
            WHEN NEW.proof_version != 1 OR
                NOT EXISTS(
                    SELECT 1 FROM index_identity_conflicts c
                    WHERE c.conflict_id = NEW.conflict_id
                    AND c.session_id = NEW.session_id AND c.generation = NEW.generation
                ) OR NOT EXISTS(
                    SELECT 1 FROM index_sessions s
                    JOIN index_identity_conflicts c ON c.session_id = s.session_id
                        AND c.generation = s.generation AND c.conflict_id = NEW.conflict_id
                    JOIN index_source_runtime rt ON rt.provider_id = s.provider_id
                        AND rt.source_id = s.source_id
                    JOIN index_session_access p ON p.session_id = s.session_id
                        AND p.generation = s.generation
                    WHERE s.session_id = NEW.session_id AND s.generation = NEW.generation
                    AND c.provider_id = s.provider_id AND c.source_id = s.source_id
                    AND s.state = 'RUNNING'
                    AND s.fencing_token = NEW.session_fencing_token
                    AND s.owner_id = NEW.owner_id
                    AND s.lease_expires_at_epoch_millis >
                        CAST(strftime('%s', 'now') AS INTEGER) * 1000
                    AND rt.active_session_id = s.session_id AND rt.generation = s.generation
                    AND rt.fencing_token = s.fencing_token
                    AND p.access_revision = NEW.access_revision AND p.access_revision = (SELECT MAX(latest.access_revision) FROM index_session_access_snapshots latest WHERE latest.session_id = p.session_id AND latest.generation = p.generation)
                )
            BEGIN SELECT RAISE(ABORT, 'invalid conflict acknowledgment ownership'); END
            """,
            """
            CREATE TRIGGER index_conflict_acknowledgments_immutable_update
            BEFORE UPDATE ON index_conflict_acknowledgments
            BEGIN SELECT RAISE(ABORT, 'conflict acknowledgments are append-only'); END
            """,
            """
            CREATE TRIGGER index_conflict_acknowledgments_immutable_delete
            BEFORE DELETE ON index_conflict_acknowledgments
            BEGIN SELECT RAISE(ABORT, 'conflict acknowledgments are append-only'); END
            """,
            """
            CREATE TRIGGER index_identity_conflicts_acknowledgment_guard
            BEFORE UPDATE OF state, acknowledgment_proof_id ON index_identity_conflicts
            WHEN OLD.state = 'OPEN' AND NEW.state = 'ACKNOWLEDGED' AND (
                NEW.acknowledgment_proof_id IS NULL OR NOT EXISTS(
                    SELECT 1 FROM index_conflict_acknowledgments a
                    JOIN index_sessions s ON s.session_id = a.session_id
                        AND s.generation = a.generation
                    JOIN index_source_runtime rt ON rt.provider_id = s.provider_id
                        AND rt.source_id = s.source_id
                    JOIN index_session_access p ON p.session_id = s.session_id
                        AND p.generation = s.generation
                    WHERE a.proof_id = NEW.acknowledgment_proof_id
                    AND a.conflict_id = OLD.conflict_id
                    AND a.session_id = OLD.session_id AND a.generation = OLD.generation
                    AND a.proof_version = 1 AND s.state = 'RUNNING'
                    AND s.fencing_token = a.session_fencing_token AND s.owner_id = a.owner_id
                    AND s.lease_expires_at_epoch_millis >
                        CAST(strftime('%s', 'now') AS INTEGER) * 1000
                    AND rt.active_session_id = s.session_id AND rt.generation = s.generation
                    AND rt.fencing_token = s.fencing_token
                    AND p.access_revision = a.access_revision AND p.access_revision = (SELECT MAX(latest.access_revision) FROM index_session_access_snapshots latest WHERE latest.session_id = p.session_id AND latest.generation = p.generation))
            )
            BEGIN SELECT RAISE(ABORT, 'conflict acknowledgment proof required'); END
            """,
            """
            CREATE TRIGGER index_identity_conflicts_open_ack_proof_guard
            BEFORE UPDATE OF state, acknowledgment_proof_id ON index_identity_conflicts
            WHEN OLD.state = 'OPEN' AND NEW.state = 'OPEN' AND
                NEW.acknowledgment_proof_id IS NOT NULL
            BEGIN SELECT RAISE(ABORT, 'open conflict acknowledgment proof is invalid'); END
            """,
            """
            CREATE TRIGGER index_identity_conflicts_acknowledgment_immutable
            BEFORE UPDATE OF state, acknowledgment_proof_id ON index_identity_conflicts
            WHEN OLD.state = 'ACKNOWLEDGED' AND (
                NEW.state != 'ACKNOWLEDGED' OR
                NEW.acknowledgment_proof_id IS NOT OLD.acknowledgment_proof_id OR
                NOT EXISTS(
                    SELECT 1 FROM index_conflict_acknowledgments a
                    WHERE a.proof_id = OLD.acknowledgment_proof_id
                    AND a.conflict_id = OLD.conflict_id
                    AND a.session_id = OLD.session_id AND a.generation = OLD.generation
                    AND a.proof_version = 1)
            )
            BEGIN SELECT RAISE(ABORT, 'acknowledged conflict history is immutable'); END
            """,
        )

    private data class LegacySession(
        val sessionId: String,
        val providerId: String,
        val sourceId: String,
        val generation: Long,
        val state: String,
        val failureReason: String?,
        val completedAt: Long?,
    )
    }
}

internal fun databaseNowMs(db: SQLiteDatabase): Long = db.rawQuery(
    "SELECT CAST(strftime('%s', 'now') AS INTEGER) * 1000",
    null,
).use { cursor ->
    if (!cursor.moveToFirst()) throw SQLiteException("Database clock unavailable")
    cursor.getLong(0)
}

private fun isBusy(error: SQLiteException): Boolean {
    val message = error.message?.lowercase().orEmpty()
    return listOf(
        "database is locked",
        "database table is locked",
        "database is busy",
        "database table is busy",
        "database locked",
        "database table locked",
        "database busy",
        "database table busy",
        "sqlite_busy",
        "sqlite_locked",
    ).any(message::contains)
}

private fun countRawDb(db: SQLiteDatabase, sql: String, args: Array<out String?>): Int =
    db.rawQuery(sql, args).use { cursor ->
        if (cursor.moveToFirst()) cursor.getInt(0) else 0
    }
