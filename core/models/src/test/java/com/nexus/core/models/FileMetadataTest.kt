package com.nexus.core.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileMetadataTest {
    private val handle = FileHandle(
        sourceId = "source",
        uri = StorageUri("content://documents/doc-1"),
        providerId = "provider",
        documentId = "doc-1",
        volumeId = "volume-1",
        isDirectory = false,
    )

    @Test
    fun unknownMetadataRemainsUnknown() {
        val metadata = FileMetadata(
            handle = handle,
            displayName = null,
            mimeType = null,
            sizeBytes = null,
            lastModifiedEpochMillis = null,
            createdEpochMillis = null,
        )

        assertNull(metadata.displayName)
        assertNull(metadata.mimeType)
        assertNull(metadata.sizeBytes)
        assertNull(metadata.lastModifiedEpochMillis)
        assertNull(metadata.createdEpochMillis)
        assertEquals(CapabilityState.UNKNOWN, metadata.capabilities.read)
        assertEquals(CapabilityState.UNKNOWN, metadata.capabilities.write)
        assertEquals(CapabilityState.UNKNOWN, metadata.capabilities.rename)
        assertEquals(CapabilityState.UNKNOWN, metadata.capabilities.delete)
    }

    @Test
    fun directoryAndProviderIdentityComeFromHandle() {
        val directoryHandle = handle.copy(isDirectory = true)
        val metadata = FileMetadata(
            handle = directoryHandle,
            displayName = "folder",
            mimeType = null,
            sizeBytes = null,
            lastModifiedEpochMillis = null,
            createdEpochMillis = null,
        )

        assertTrue(metadata.isDirectory)
        assertEquals("provider", metadata.providerId)
        assertFalse(handle.isDirectory)
    }

    @Test(expected = IllegalArgumentException::class)
    fun negativeSizeIsRejected() {
        FileMetadata(
            handle = handle,
            displayName = "file",
            mimeType = null,
            sizeBytes = -1,
            lastModifiedEpochMillis = null,
            createdEpochMillis = null,
        )
    }
}
