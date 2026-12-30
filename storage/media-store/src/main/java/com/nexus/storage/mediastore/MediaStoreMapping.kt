package com.nexus.storage.mediastore

import android.annotation.TargetApi
import android.content.ContentUris
import android.database.Cursor
import android.net.Uri
import android.provider.BaseColumns
import android.provider.MediaStore
import com.nexus.core.models.CapabilityState
import com.nexus.core.models.FileHandle
import com.nexus.core.models.FileCapabilities
import com.nexus.core.models.FileMetadata

internal fun mediaStoreCollectionUri(
    collection: MediaStoreCollection,
    volumeId: String?,
    apiLevel: Int,
): Uri {
    if (apiLevel >= 29) return mediaStoreCollectionUriApi29(collection, volumeId)
    if (collection == MediaStoreCollection.DOWNLOADS) {
        throw UnsupportedOperationException("Downloads collection requires API 29")
    }
    return when (collection) {
        MediaStoreCollection.IMAGES -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        MediaStoreCollection.VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        MediaStoreCollection.AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        MediaStoreCollection.DOWNLOADS -> throw UnsupportedOperationException("Downloads requires API 29")
    }
}

@TargetApi(29)
private fun mediaStoreCollectionUriApi29(
    collection: MediaStoreCollection,
    volumeId: String?,
): Uri {
    val volume = requireNotNull(volumeId) { "A MediaStore volume ID is required on API 29+" }
    return when (collection) {
        MediaStoreCollection.IMAGES -> MediaStore.Images.Media.getContentUri(volume)
        MediaStoreCollection.VIDEO -> MediaStore.Video.Media.getContentUri(volume)
        MediaStoreCollection.AUDIO -> MediaStore.Audio.Media.getContentUri(volume)
        MediaStoreCollection.DOWNLOADS -> MediaStore.Downloads.getContentUri(volume)
    }
}

internal fun mediaStoreItemUri(collectionUri: Uri, id: Long): Uri =
    ContentUris.withAppendedId(collectionUri, id)

internal data class MediaStoreItemSnapshot(
    val id: Long? = null,
    val displayName: String? = null,
    val mimeType: String? = null,
    val sizeBytes: Long? = null,
    val dateModifiedSeconds: Long? = null,
    val dateAddedSeconds: Long? = null,
    val isPending: Boolean? = null,
)

internal class MediaStoreCursorMapper {
    fun snapshot(cursor: Cursor): MediaStoreItemSnapshot {
        val pending = cursor.longColumn(MediaStore.MediaColumns.IS_PENDING)?.let { value ->
            when (value) {
                0L -> false
                1L -> true
                else -> null
            }
        }
        return MediaStoreItemSnapshot(
            id = cursor.longColumn(BaseColumns._ID),
            displayName = cursor.stringColumn(MediaStore.MediaColumns.DISPLAY_NAME),
            mimeType = cursor.stringColumn(MediaStore.MediaColumns.MIME_TYPE),
            sizeBytes = cursor.longColumn(MediaStore.MediaColumns.SIZE),
            dateModifiedSeconds = cursor.longColumn(MediaStore.MediaColumns.DATE_MODIFIED),
            dateAddedSeconds = cursor.longColumn(MediaStore.MediaColumns.DATE_ADDED),
            isPending = pending,
        )
    }

    fun requiredId(cursor: Cursor): Long = snapshotId(cursor)
        ?: throw IllegalArgumentException("MediaStore row is missing a valid _ID")

    private fun snapshotId(cursor: Cursor): Long? = cursor.longColumn(BaseColumns._ID)
        ?.takeIf { it >= 0 }

    private fun Cursor.stringColumn(column: String): String? {
        val index = getColumnIndex(column)
        if (index < 0 || isNull(index)) return null
        return try {
            getString(index)?.takeIf { it.isNotBlank() }
        } catch (error: RuntimeException) {
            null
        }
    }

    private fun Cursor.longColumn(column: String): Long? {
        val index = getColumnIndex(column)
        if (index < 0 || isNull(index)) return null
        return try {
            getString(index)?.trim()?.toLongOrNull()
        } catch (error: RuntimeException) {
            null
        }
    }
}

internal object MediaStoreMetadataMapper {
    fun toMetadata(
        handle: FileHandle,
        snapshot: MediaStoreItemSnapshot,
        readCapability: CapabilityState,
    ): FileMetadata = FileMetadata(
        handle = handle,
        displayName = snapshot.displayName,
        mimeType = snapshot.mimeType,
        sizeBytes = snapshot.sizeBytes?.takeIf { it >= 0 },
        lastModifiedEpochMillis = secondsToMillis(snapshot.dateModifiedSeconds),
        createdEpochMillis = secondsToMillis(snapshot.dateAddedSeconds),
        capabilities = FileCapabilities(
            read = readCapability,
            write = CapabilityState.UNKNOWN,
            rename = CapabilityState.UNKNOWN,
            delete = CapabilityState.UNKNOWN,
        ),
    )

    private fun secondsToMillis(value: Long?): Long? {
        if (value == null || value <= 0 || value > Long.MAX_VALUE / 1_000) return null
        return value * 1_000
    }
}

internal object MediaStoreInputValidator {
    private const val DEFAULT_BINARY_MIME_TYPE = "application/octet-stream"

    fun displayName(value: String): String {
        require(value.isNotBlank() && value.length <= 255) { "Invalid display name length" }
        require(value.none { it == '/' || it == '\\' || it == '\u0000' }) {
            "Invalid display name characters"
        }
        return value
    }

    fun mimeType(value: String?): String {
        val result = value ?: DEFAULT_BINARY_MIME_TYPE
        require(result.isNotBlank() && result.none { it.isISOControl() }) { "Invalid MIME type" }
        return result
    }
}
