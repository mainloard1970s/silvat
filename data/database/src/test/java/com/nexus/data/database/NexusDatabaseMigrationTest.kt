package com.nexus.data.database

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import com.nexus.core.models.StorageSourceAccessState
import com.nexus.core.models.StorageSourceDescriptor
import com.nexus.core.models.StorageSourceKind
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
class NexusDatabaseMigrationTest {
    private lateinit var context: Context
    private lateinit var database: NexusDatabase

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(TEST_DATABASE)
    }

    @After
    fun tearDown() {
        if (::database.isInitialized) runBlocking { database.close() }
        context.deleteDatabase(TEST_DATABASE)
    }

    @Test
    fun freshDatabaseIsVersionThreeWithIndexTables() = runBlocking {
        database = NexusDatabase(context, TEST_DATABASE)

        database.read { db ->
            assertEquals(3, db.version)
            assertTrue(tableExists(db, "indexed_files"))
            assertTrue(tableExists(db, "index_sessions"))
            assertTrue(tableExists(db, "directory_index_states"))
            assertTrue(tableExists(db, "index_identity_conflicts"))
        }
    }

    @Test
    fun versionOneMigratesThroughTwoToThreeWithoutLosingRows() = runBlocking {
        createLegacyDatabase(1)
        database = NexusDatabase(context, TEST_DATABASE)
        val store = SqliteStorageSourceDescriptorStore(database)

        val restored = store.find(PROVIDER, SOURCE)!!
        assertEquals("legacy", restored.displayName)
        assertFalse(restored.removalPending)
        assertEquals(2, restored.schemaVersion)
        database.read { db ->
            assertEquals(3, db.version)
            assertTrue(tableExists(db, "indexed_files"))
            assertEquals(1, count(db, "unrelated_records"))
        }
    }

    @Test
    fun versionTwoMigratesToThreeAndPreservesRemovalState() = runBlocking {
        createLegacyDatabase(2)
        database = NexusDatabase(context, TEST_DATABASE)
        val store = SqliteStorageSourceDescriptorStore(database)

        val restored = store.find(PROVIDER, SOURCE)!!
        assertTrue(restored.removalPending)
        assertFalse(restored.enabled)
        database.read { db ->
            assertEquals(3, db.version)
            assertEquals(1, count(db, "unrelated_records"))
        }
    }

    @Test
    fun interruptedMigrationRollsBackAndPreservesLegacyRows() = runBlocking {
        createLegacyDatabase(2)
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(TEST_DATABASE), null).use { db ->
            db.execSQL("CREATE TABLE index_sessions (session_id TEXT PRIMARY KEY)")
        }
        database = NexusDatabase(context, TEST_DATABASE)

        assertThrows(SQLiteException::class.java) {
            runBlocking { database.read { db -> db.query("storage_sources", null, null, null, null, null, null).close() } }
        }
        database.close()

        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(TEST_DATABASE), null).use { db ->
            assertEquals(2, db.version)
            assertEquals(1, count(db, "storage_sources"))
            assertEquals(1, count(db, "unrelated_records"))
        }
    }

    private fun createLegacyDatabase(version: Int) {
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(TEST_DATABASE), null).use { db ->
            if (version == 1) {
                db.execSQL(NexusDatabase.CREATE_STORAGE_SOURCES_V1)
            } else {
                db.execSQL(NexusDatabase.CREATE_STORAGE_SOURCES_V2)
            }
            db.execSQL(NexusDatabase.CREATE_STORAGE_SOURCES_INDEX)
            db.execSQL("CREATE TABLE unrelated_records (id TEXT PRIMARY KEY)")
            db.execSQL("INSERT INTO unrelated_records VALUES ('keep')")
            val values = ContentValues().apply {
                put("provider_id", PROVIDER)
                put("source_id", SOURCE)
                put("kind", StorageSourceKind.COLLECTION.name)
                put("category", "IMAGES")
                put("volume_id", "volume")
                put("display_name", "legacy")
                put("registered_at_epoch_millis", 1L)
                put("last_successful_access_check_epoch_millis", 2L)
                put("last_access_state", StorageSourceAccessState.ACCESSIBLE.name)
                put("enabled", if (version == 2) 0 else 1)
                put("descriptor_schema_version", 1)
                if (version == 2) put("removal_pending", 1)
            }
            db.insertOrThrow("storage_sources", null, values)
            db.setVersion(version)
        }
    }

    private fun tableExists(db: SQLiteDatabase, table: String): Boolean = db.rawQuery(
        "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = ?",
        arrayOf(table),
    ).use { cursor ->
        cursor.moveToFirst()
        cursor.getInt(0) == 1
    }

    private fun count(db: SQLiteDatabase, table: String): Int = db.rawQuery(
        "SELECT COUNT(*) FROM $table",
        null,
    ).use { cursor ->
        cursor.moveToFirst()
        cursor.getInt(0)
    }

    private companion object {
        const val TEST_DATABASE = "nexus-migration-test.db"
        const val PROVIDER = "media-store"
        const val SOURCE = "source"
    }
}
