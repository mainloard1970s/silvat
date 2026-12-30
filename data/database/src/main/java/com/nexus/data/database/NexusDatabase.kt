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
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion == 1 && newVersion == 2) {
                db.execSQL("ALTER TABLE storage_sources ADD COLUMN removal_pending INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE storage_sources SET descriptor_schema_version = 2")
                db.execSQL(CREATE_STORAGE_SOURCES_INDEX)
                return
            }
            throw SQLiteException("Unsupported database upgrade: $oldVersion->$newVersion")
        }

        override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            throw SQLiteException("Database downgrades are not supported: $oldVersion->$newVersion")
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
        const val DATABASE_VERSION = 2
        const val TABLE_STORAGE_SOURCES = "storage_sources"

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
    }
}
