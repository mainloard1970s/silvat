package com.nexus.data.database

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteException
import com.nexus.core.models.StorageSourceAccessState
import com.nexus.core.models.StorageSourceDescriptor
import com.nexus.core.models.StorageSourceKind
import com.nexus.core.storageapi.StorageException
import com.nexus.core.storageapi.StorageSourceDescriptorStore

class SqliteStorageSourceDescriptorStore(
    private val database: NexusDatabase,
) : StorageSourceDescriptorStore {
    override suspend fun find(providerId: String, sourceId: String): StorageSourceDescriptor? =
        withStoreErrors {
            database.read { db ->
                db.query(
                    NexusDatabase.TABLE_STORAGE_SOURCES,
                    null,
                    "$PROVIDER_ID = ? AND $SOURCE_ID = ?",
                    arrayOf(providerId, sourceId),
                    null,
                    null,
                    null,
                    "1",
                ).use { cursor ->
                    if (cursor.moveToFirst()) cursor.toDescriptor() else null
                }
            }
        }

    override suspend fun findAll(providerId: String?): List<StorageSourceDescriptor> =
        withStoreErrors {
            database.read { db ->
                val selection = providerId?.let { "$PROVIDER_ID = ?" }
                val args = providerId?.let { arrayOf(it) }
                db.query(
                    NexusDatabase.TABLE_STORAGE_SOURCES,
                    null,
                    selection,
                    args,
                    null,
                    null,
                    "$PROVIDER_ID ASC, $SOURCE_ID ASC",
                ).use { cursor ->
                    buildList {
                        while (cursor.moveToNext()) add(cursor.toDescriptor())
                    }
                }
            }
        }

    override suspend fun upsert(descriptor: StorageSourceDescriptor) = withStoreErrors {
        database.write { db ->
            val values = descriptor.toContentValues()
            val updated = db.update(
                NexusDatabase.TABLE_STORAGE_SOURCES,
                values,
                "$PROVIDER_ID = ? AND $SOURCE_ID = ?",
                arrayOf(descriptor.providerId, descriptor.sourceId),
            )
            if (updated == 0) {
                db.insertOrThrow(NexusDatabase.TABLE_STORAGE_SOURCES, null, values)
            }
        }
    }

    override suspend fun replaceAll(descriptors: List<StorageSourceDescriptor>) = withStoreErrors {
        database.write { db ->
            db.delete(NexusDatabase.TABLE_STORAGE_SOURCES, null, null)
            descriptors.forEach { descriptor ->
                db.insertOrThrow(NexusDatabase.TABLE_STORAGE_SOURCES, null, descriptor.toContentValues())
            }
        }
    }

    override suspend fun delete(providerId: String, sourceId: String): Boolean = withStoreErrors {
        database.write { db ->
            db.delete(
                NexusDatabase.TABLE_STORAGE_SOURCES,
                "$PROVIDER_ID = ? AND $SOURCE_ID = ?",
                arrayOf(providerId, sourceId),
            ) > 0
        }
    }

    private suspend fun <T> withStoreErrors(block: suspend () -> T): T {
        try {
            return block()
        } catch (error: StorageException) {
            throw error
        } catch (error: SQLiteException) {
            throw StorageException.UnknownFailure(null, error)
        } catch (error: IllegalArgumentException) {
            throw StorageException.InvalidHandle(null, "Invalid persisted source descriptor", error)
        }
    }

    private fun StorageSourceDescriptor.toContentValues(): ContentValues = ContentValues().apply {
        put(PROVIDER_ID, providerId)
        put(SOURCE_ID, sourceId)
        put(KIND, kind.name)
        putNullable(CATEGORY, category)
        putNullable(VOLUME_ID, volumeId)
        putNullable(DISPLAY_NAME, displayName)
        putNullable(REGISTERED_AT, registeredAtEpochMillis)
        putNullable(LAST_SUCCESSFUL_ACCESS_CHECK, lastSuccessfulAccessCheckEpochMillis)
        put(LAST_ACCESS_STATE, lastAccessState.name)
        put(ENABLED, if (enabled) 1 else 0)
        put(REMOVAL_PENDING, if (removalPending) 1 else 0)
        put(DESCRIPTOR_SCHEMA_VERSION, schemaVersion)
    }

    private fun ContentValues.putNullable(column: String, value: String?) {
        if (value == null) putNull(column) else put(column, value)
    }

    private fun ContentValues.putNullable(column: String, value: Long?) {
        if (value == null) putNull(column) else put(column, value)
    }

    private fun Cursor.toDescriptor(): StorageSourceDescriptor {
        try {
            return StorageSourceDescriptor(
                sourceId = getString(SOURCE_ID),
                providerId = getString(PROVIDER_ID),
                kind = StorageSourceKind.valueOf(getString(KIND)),
                category = getNullableString(CATEGORY),
                volumeId = getNullableString(VOLUME_ID),
                displayName = getNullableString(DISPLAY_NAME),
                registeredAtEpochMillis = getNullableLong(REGISTERED_AT),
                lastSuccessfulAccessCheckEpochMillis = getNullableLong(LAST_SUCCESSFUL_ACCESS_CHECK),
                lastAccessState = StorageSourceAccessState.valueOf(getString(LAST_ACCESS_STATE)),
                enabled = when (getInt(ENABLED)) {
                    0 -> false
                    1 -> true
                    else -> throw IllegalArgumentException("Invalid enabled flag")
                },
                removalPending = when (getInt(REMOVAL_PENDING)) {
                    0 -> false
                    1 -> true
                    else -> throw IllegalArgumentException("Invalid removal flag")
                },
                schemaVersion = getInt(DESCRIPTOR_SCHEMA_VERSION),
            )
        } catch (error: StorageException) {
            throw error
        } catch (error: RuntimeException) {
            throw StorageException.InvalidHandle(null, "Invalid persisted source descriptor", error)
        }
    }

    private fun Cursor.getString(column: String): String = getString(getColumnIndexOrThrow(column))

    private fun Cursor.getNullableString(column: String): String? {
        val index = getColumnIndexOrThrow(column)
        return if (isNull(index)) null else getString(index)
    }

    private fun Cursor.getNullableLong(column: String): Long? {
        val index = getColumnIndexOrThrow(column)
        return if (isNull(index)) null else getLong(index)
    }

    private fun Cursor.getInt(column: String): Int = getInt(getColumnIndexOrThrow(column))

    private companion object {
        const val PROVIDER_ID = "provider_id"
        const val SOURCE_ID = "source_id"
        const val KIND = "kind"
        const val CATEGORY = "category"
        const val VOLUME_ID = "volume_id"
        const val DISPLAY_NAME = "display_name"
        const val REGISTERED_AT = "registered_at_epoch_millis"
        const val LAST_SUCCESSFUL_ACCESS_CHECK = "last_successful_access_check_epoch_millis"
        const val LAST_ACCESS_STATE = "last_access_state"
        const val ENABLED = "enabled"
        const val REMOVAL_PENDING = "removal_pending"
        const val DESCRIPTOR_SCHEMA_VERSION = "descriptor_schema_version"
    }
}
