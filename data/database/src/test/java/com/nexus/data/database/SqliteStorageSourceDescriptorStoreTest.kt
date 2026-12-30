package com.nexus.data.database

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.nexus.core.models.StorageSourceAccessState
import com.nexus.core.models.StorageSourceDescriptor
import com.nexus.core.models.StorageSourceKind
import com.nexus.core.storageapi.StorageException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class SqliteStorageSourceDescriptorStoreTest {
    private lateinit var context: Context
    private lateinit var database: NexusDatabase
    private lateinit var store: SqliteStorageSourceDescriptorStore

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(TEST_DATABASE)
        database = NexusDatabase(context, TEST_DATABASE)
        store = SqliteStorageSourceDescriptorStore(database)
    }

    @After
    fun tearDown() {
        runBlocking { database.close() }
        context.deleteDatabase(TEST_DATABASE)
    }

    @Test
    fun roundTripUsesProviderAndSourceIdentity() = runBlocking {
        val original = descriptor()
        store.upsert(original)
        store.upsert(original.copy(displayName = "Renamed"))

        assertEquals("Renamed", store.find("media-store", "source")?.displayName)
        assertEquals(1, store.findAll().size)
        assertNull(store.find("saf", "source"))
    }

    @Test
    fun interruptedReplaceRollsBackAllRows() = runBlocking {
        val original = descriptor()
        store.upsert(original)

        assertThrows(StorageException.UnknownFailure::class.java) {
            runBlocking {
                store.replaceAll(
                    listOf(
                        original.copy(displayName = "changed"),
                        original.copy(displayName = "duplicate"),
                    ),
                )
            }
        }

        assertEquals("original", store.find("media-store", "source")?.displayName)
    }

    @Test
    fun migrationPreservesRowsAndAddsRemovalState() = runBlocking {
        database.close()
        context.deleteDatabase(TEST_DATABASE)
        val legacy = SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(TEST_DATABASE), null)
        legacy.execSQL(NexusDatabase.CREATE_STORAGE_SOURCES_V1)
        legacy.execSQL(NexusDatabase.CREATE_STORAGE_SOURCES_INDEX)
        legacy.insertOrThrow(NexusDatabase.TABLE_STORAGE_SOURCES, null, legacyValues())
        legacy.setVersion(1)
        legacy.close()

        database = NexusDatabase(context, TEST_DATABASE)
        store = SqliteStorageSourceDescriptorStore(database)

        val restored = store.find("media-store", "source")!!
        assertEquals("legacy", restored.displayName)
        assertFalse(restored.removalPending)
        assertEquals(2, restored.schemaVersion)
        database.read { db ->
            db.query(
                NexusDatabase.TABLE_STORAGE_SOURCES,
                arrayOf("removal_pending", "descriptor_schema_version"),
                null,
                null,
                null,
                null,
                null,
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(0, cursor.getInt(0))
                assertEquals(2, cursor.getInt(1))
            }
        }
    }

    @Test
    fun deletingSourceDoesNotDeleteUnrelatedRecords() = runBlocking {
        val original = descriptor()
        store.upsert(original)
        database.write { db ->
            db.execSQL("CREATE TABLE unrelated_records (file_id TEXT PRIMARY KEY, source_id TEXT)")
            db.execSQL("INSERT INTO unrelated_records VALUES ('file-1', 'source')")
        }

        assertTrue(store.delete("media-store", "source"))

        database.read { db ->
            db.query("unrelated_records", null, null, null, null, null, null).use { cursor ->
                assertEquals(1, cursor.count)
                assertTrue(cursor.moveToFirst())
                assertEquals("file-1", cursor.getString(0))
            }
        }
        assertNull(store.find("media-store", "source"))
    }

    private fun descriptor() = StorageSourceDescriptor(
        sourceId = "source",
        providerId = "media-store",
        kind = StorageSourceKind.COLLECTION,
        category = "IMAGES",
        volumeId = "external_primary",
        displayName = "original",
        registeredAtEpochMillis = 100L,
        lastSuccessfulAccessCheckEpochMillis = 101L,
        lastAccessState = StorageSourceAccessState.ACCESSIBLE,
    )

    private fun legacyValues() = ContentValues().apply {
        put("provider_id", "media-store")
        put("source_id", "source")
        put("kind", "COLLECTION")
        put("category", "IMAGES")
        put("volume_id", "external_primary")
        put("display_name", "legacy")
        put("registered_at_epoch_millis", 100L)
        putNull("last_successful_access_check_epoch_millis")
        put("last_access_state", "ACCESSIBLE")
        put("enabled", 1)
        put("descriptor_schema_version", 1)
    }

    private companion object {
        const val TEST_DATABASE = "nexus-source-store-test.db"
    }
}
