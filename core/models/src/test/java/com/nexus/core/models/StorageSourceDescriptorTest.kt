package com.nexus.core.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StorageSourceDescriptorTest {
    @Test
    fun descriptorSupportsDurableLifecycleFields() {
        val descriptor = StorageSourceDescriptor(
            sourceId = "source",
            providerId = "media-store",
            kind = StorageSourceKind.COLLECTION,
            category = "IMAGES",
            volumeId = "external_primary",
            displayName = "Images",
            registeredAtEpochMillis = 100L,
            lastSuccessfulAccessCheckEpochMillis = 101L,
            lastAccessState = StorageSourceAccessState.ACCESSIBLE,
            enabled = false,
            removalPending = true,
        )

        assertEquals(2, descriptor.schemaVersion)
        assertTrue(descriptor.removalPending)
        assertEquals(StorageSourceAccessState.ACCESSIBLE, descriptor.lastAccessState)
    }

    @Test
    fun removalPendingRequiresDisabledSource() {
        assertThrows(IllegalArgumentException::class.java) {
            StorageSourceDescriptor(
                sourceId = "source",
                providerId = "media-store",
                kind = StorageSourceKind.COLLECTION,
                enabled = true,
                removalPending = true,
            )
        }
    }

    @Test
    fun blankIdentityIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            StorageSourceDescriptor(
                sourceId = " ",
                providerId = "media-store",
                kind = StorageSourceKind.COLLECTION,
            )
        }
    }
}
