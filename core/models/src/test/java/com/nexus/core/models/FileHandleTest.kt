package com.nexus.core.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FileHandleTest {
    private fun handle(
        providerId: String = "provider",
        sourceId: String = "source",
        documentId: String? = "doc-1",
        volumeId: String? = "volume-1",
        isDirectory: Boolean = false,
        uri: String = "content://documents/doc-1",
    ) = FileHandle(
        sourceId = sourceId,
        uri = StorageUri(uri),
        providerId = providerId,
        documentId = documentId,
        volumeId = volumeId,
        isDirectory = isDirectory,
    )

    @Test
    fun identityIsScopedByProviderSourceAndVolume() {
        val original = handle()
        assertNotEquals(original.identityKey, original.copy(providerId = "other").identityKey)
        assertNotEquals(original.identityKey, original.copy(sourceId = "other").identityKey)
        assertNotEquals(original.identityKey, original.copy(volumeId = "volume-2").identityKey)
    }

    @Test
    fun documentIdentityIsStableWhenUriChanges() {
        val original = handle(uri = "content://documents/first")
        val renamed = original.copy(uri = StorageUri("content://documents/second"))

        assertEquals(original.identityKey, renamed.identityKey)
        assertNotEquals(original, renamed)
    }

    @Test
    fun uriFallbackAndDirectoryKindAreRepresented() {
        val withoutDocument = handle(documentId = null, uri = "content://documents/fallback")
        assertTrue(withoutDocument.identityKey.contains("uri:"))
        assertTrue(withoutDocument.identityKey.contains("content://documents/fallback"))

        val directory = handle(isDirectory = true)
        assertTrue(directory.isDirectory)
        assertNotEquals(handle(), directory)
    }

    @Test
    fun identityFieldsCannotCollideThroughDelimiters() {
        assertNotEquals(
            handle(providerId = "a|b", sourceId = "c").identityKey,
            handle(providerId = "a", sourceId = "b|c").identityKey,
        )
        assertNotEquals(
            handle(volumeId = "x|document:y", documentId = "z").identityKey,
            handle(volumeId = "x", documentId = "y|document:z").identityKey,
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun blankProviderIsRejected() {
        handle(providerId = " ")
    }
}
