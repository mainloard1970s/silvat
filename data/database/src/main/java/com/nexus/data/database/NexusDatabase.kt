package com.nexus.data.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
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
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (newVersion != 2 && newVersion != 3) {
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
            if (version != newVersion) {
                throw SQLiteException("Unsupported database upgrade: $oldVersion->$newVersion")
            }
        }

        override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            throw SQLiteException("Database downgrades are not supported: $oldVersion->$newVersion")
        }

        private fun migrate1To2(db: SQLiteDatabase) {
            db.execSQL("ALTER TABLE storage_sources ADD COLUMN removal_pending INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE storage_sources SET descriptor_schema_version = 2")
            db.execSQL(CREATE_STORAGE_SOURCES_INDEX)
        }

        private fun migrate2To3(db: SQLiteDatabase) {
            createIndexSchema(db)
        }

        private fun createIndexSchema(db: SQLiteDatabase) {
            INDEX_SCHEMA_STATEMENTS.forEach(db::execSQL)
        }
    }

    suspend fun <T> read(block: (SQLiteDatabase) -> T): T = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        block(helper.readableDatabase)
    }

    suspend fun <T> write(block: (SQLiteDatabase) -> T): T = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val result = block(db)
            currentCoroutineContext().ensureActive()
            db.setTransactionSuccessful()
            result
        } finally {
            db.endTransaction()
        }
    }

    suspend fun close() = withContext(Dispatchers.IO) { helper.close() }

    internal companion object {
        const val DATABASE_NAME = "nexus-storage.db"
        const val DATABASE_VERSION = 3
        const val TABLE_STORAGE_SOURCES = "storage_sources"
        const val TABLE_INDEX_SOURCE_RUNTIME = "index_source_runtime"
        const val TABLE_INDEX_SESSIONS = "index_sessions"
        const val TABLE_DIRECTORY_INDEX_STATES = "directory_index_states"
        const val TABLE_INDEXED_FILES = "indexed_files"
        const val TABLE_INDEX_OBSERVATIONS = "index_observations"
        const val TABLE_INDEX_PAGE_COMMITS = "index_page_commits"
        const val TABLE_INDEX_IDENTITY_CONFLICTS = "index_identity_conflicts"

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
    }
}
