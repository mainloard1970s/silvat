package com.nexus.storage.mediastore

import android.database.MatrixCursor
import android.provider.BaseColumns
import android.provider.MediaStore
import com.nexus.core.models.CapabilityState
import com.nexus.core.models.FileHandle
import com.nexus.core.models.StorageUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaStoreMappingTest {
    @Test
    fun collectionUrisRespectApiLevelVolumeAndDownloadsSupport() {
        assertEquals(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            mediaStoreCollectionUri(MediaStoreCollection.IMAGES, null, 28),
        )
        assertEquals(
            MediaStore.Images.Media.getContentUri("secondary"),
            mediaStoreCollectionUri(MediaStoreCollection.IMAGES, "secondary", 29),
        )
        assertEquals(
            MediaStore.Downloads.getContentUri("external_primary"),
            mediaStoreCollectionUri(MediaStoreCollection.DOWNLOADS, "external_primary", 29),
        )
        assertThrows(UnsupportedOperationException::class.java) {
            mediaStoreCollectionUri(MediaStoreCollection.DOWNLOADS, null, 28)
        }
    }

    @Test
    fun metadataMappingPreservesUnknownsAndConvertsSeconds() {
        val handle = FileHandle(
            sourceId = "source",
            uri = StorageUri("content://media/external/images/media/7"),
            providerId = MEDIA_STORE_PROVIDER_ID,
            documentId = "7",
            volumeId = "external_primary",
            isDirectory = false,
        )
        val snapshot = MediaStoreItemSnapshot(
            id = 7,
            displayName = null,
            mimeType = null,
            sizeBytes = -1,
            dateModifiedSeconds = 2,
            dateAddedSeconds = 3,
        )

        val metadata = MediaStoreMetadataMapper.toMetadata(
            handle,
            snapshot,
            CapabilityState.SUPPORTED,
        )

        assertNull(metadata.displayName)
        assertNull(metadata.mimeType)
        assertNull(metadata.sizeBytes)
        assertEquals(2_000L, metadata.lastModifiedEpochMillis)
        assertEquals(3_000L, metadata.createdEpochMillis)
        assertEquals(CapabilityState.UNKNOWN, metadata.capabilities.write)
        assertEquals(CapabilityState.UNKNOWN, metadata.capabilities.rename)
        assertEquals(CapabilityState.UNKNOWN, metadata.capabilities.delete)
    }

    @Test
    fun malformedCursorValuesRemainUnknown() {
        val cursor = MatrixCursor(
            arrayOf(
                BaseColumns._ID,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.IS_PENDING,
                MediaStore.MediaColumns.DISPLAY_NAME,
            ),
        )
        cursor.addRow(listOf("bad", "bad", "bad", "bad", "  "))
        cursor.moveToFirst()

        val snapshot = MediaStoreCursorMapper().snapshot(cursor)

        assertNull(snapshot.id)
        assertNull(snapshot.sizeBytes)
        assertNull(snapshot.dateModifiedSeconds)
        assertNull(snapshot.isPending)
        assertNull(snapshot.displayName)
        cursor.close()
    }

    @Test
    fun cursorMappingReadsIdsAndPendingState() {
        val cursor = MatrixCursor(
            arrayOf(
                BaseColumns._ID,
                MediaStore.MediaColumns.IS_PENDING,
                MediaStore.MediaColumns.DISPLAY_NAME,
            ),
        )
        cursor.addRow(listOf(9L, 1, "pending.jpg"))
        cursor.moveToFirst()

        val snapshot = MediaStoreCursorMapper().snapshot(cursor)

        assertEquals(9L, snapshot.id)
        assertEquals(true, snapshot.isPending)
        assertEquals("pending.jpg", snapshot.displayName)
        cursor.close()
    }
}
