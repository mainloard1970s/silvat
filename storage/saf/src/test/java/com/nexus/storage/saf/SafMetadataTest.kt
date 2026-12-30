package com.nexus.storage.saf

import com.nexus.core.models.CapabilityState
import com.nexus.core.models.FileHandle
import com.nexus.core.models.StorageUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SafMetadataTest {
    private val handle = FileHandle(
        sourceId = "source",
        uri = StorageUri("content://documents/document/file"),
        providerId = "saf",
        documentId = "file",
        isDirectory = false,
    )

    @Test
    fun unknownMetadataAndCapabilitiesStayUnknown() {
        val metadata = SafMetadataMapper.toMetadata(handle, SafDocumentSnapshot(), canRead = false)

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
    fun providerFlagsMapToCapabilitiesAndDirectoryStatus() {
        val snapshot = SafDocumentSnapshot(
            displayName = "folder",
            mimeType = "vnd.android.document/directory",
            sizeBytes = -1,
            lastModifiedEpochMillis = 0,
            isDirectory = true,
            capabilityFlags = SafCapabilityFlags(
                writeSupported = false,
                deleteSupported = true,
                renameSupported = false,
                createSupported = true,
            ),
        )

        val metadata = SafMetadataMapper.toMetadata(handle, snapshot, canRead = true)

        assertTrue(metadata.isDirectory)
        assertNull(metadata.sizeBytes)
        assertNull(metadata.lastModifiedEpochMillis)
        assertEquals(CapabilityState.SUPPORTED, metadata.capabilities.read)
        assertEquals(CapabilityState.UNSUPPORTED, metadata.capabilities.write)
        assertEquals(CapabilityState.SUPPORTED, metadata.capabilities.delete)
        assertEquals(CapabilityState.UNSUPPORTED, metadata.capabilities.rename)
    }

    @Test
    fun unsafeNamesAndMimeTypesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            SafInputValidator.displayName("../secret")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SafInputValidator.mimeType("bad\ntype")
        }
        assertEquals("application/octet-stream", SafInputValidator.mimeType(null))
    }
}
