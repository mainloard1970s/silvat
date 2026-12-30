package com.nexus.core.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileIndexModelsTest {
    @Test
    fun providerIdentityIncludesCompleteScopeAndAvoidsDelimiterCollisions() {
        val original = FileIdentity.providerDocument("provider", "source", "volume", "document")
        val otherProvider = original.copy(providerId = "other")
        val otherSource = original.copy(sourceId = "other")
        val otherVolume = original.copy(volumeId = "other")

        assertNotEquals(original.providerIdentityKey, otherProvider.providerIdentityKey)
        assertNotEquals(original.providerIdentityKey, otherSource.providerIdentityKey)
        assertNotEquals(original.providerIdentityKey, otherVolume.providerIdentityKey)

        val first = FileIdentity.providerDocument("a|b", "c", null, "d")
        val second = FileIdentity.providerDocument("a", "b|c", null, "d")
        assertNotEquals(first.providerIdentityKey, second.providerIdentityKey)
    }

    @Test
    fun unknownAndLocationOnlyIdentitiesHaveNoDurableProviderKey() {
        val handle = FileHandle(
            sourceId = "source",
            uri = StorageUri("content://provider/documents/private-name"),
            providerId = "provider",
            documentId = null,
            volumeId = null,
            isDirectory = false,
        )
        val identity = FileIdentity.fromHandle(handle)

        assertEquals(FileIdentityKind.LOCATION_ONLY, identity.kind)
        assertNull(identity.providerIdentityKey)
        assertNull(FileIdentity.unknown("provider", "source", null).providerIdentityKey)
    }

    @Test
    fun locatorPersistenceDistinguishesReconstructibleAndUnreconstructibleValues() {
        val withDocument = FileHandle(
            sourceId = "source",
            uri = StorageUri("content://provider/tree/root/document/private-name"),
            providerId = "provider",
            documentId = "document",
            volumeId = "volume",
            isDirectory = false,
        )
        val location = FileLocation.fromHandle(withDocument, 10L)
        val restored = FileLocation.restored(
            providerId = location.providerId,
            sourceId = location.sourceId,
            volumeId = location.volumeId,
            locator = location.locator,
            observedAtEpochMillis = location.observedAtEpochMillis,
        )

        assertEquals(FileLocatorKind.PROVIDER_DOCUMENT, location.locator.kind)
        assertTrue(location.canReconstruct)
        assertNull(restored.uri)
        assertEquals(location.locationKey, restored.locationKey)

        val withoutDocument = withDocument.copy(documentId = null)
        val unknownLocation = FileLocation.fromHandle(withoutDocument, 11L)
        assertEquals(FileLocatorKind.UNRECONSTRUCTIBLE, unknownLocation.locator.kind)
        assertTrue(unknownLocation.requiresRevalidation)
        assertNull(unknownLocation.locationKey)
    }

    @Test
    fun opaqueLocatorDoesNotBecomeDurableIdentity() {
        val identity = FileIdentity.locationOnly("provider", "source", null)
        val location = FileLocation(
            providerId = "provider",
            sourceId = "source",
            volumeId = null,
            uri = StorageUri("content://provider/private"),
            locator = FileLocator.opaque("provider-approved-opaque-value"),
            observedAtEpochMillis = 10L,
        )

        assertNull(identity.providerIdentityKey)
        assertEquals(FileLocatorKind.OPAQUE, location.locator.kind)
        assertTrue(location.canReconstruct)
    }

    @Test
    fun directoryIdentityIsIndependentOfDisplayNameAndUri() {
        val root = DirectoryIdentity.sourceRoot("provider", "source", "volume")
        val sameRoot = DirectoryIdentity.sourceRoot("provider", "source", "volume")
        val otherVolume = DirectoryIdentity.sourceRoot("provider", "source", "other")
        val locationOnly = DirectoryIdentity(
            providerId = "provider",
            sourceId = "source",
            kind = DirectoryIdentityKind.LOCATION_ONLY,
        )

        assertEquals(root.directoryKey, sameRoot.directoryKey)
        assertNotEquals(root.directoryKey, otherVolume.directoryKey)
        assertTrue(root.resumeCompatible)
        assertNull(locationOnly.directoryKey)
        assertTrue(!locationOnly.resumeCompatible)
    }
}
