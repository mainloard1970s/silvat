package com.nexus.storage.saf

import com.nexus.core.models.StorageUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SafSourceIdentityTest {
    @Test
    fun sourceIdentitySeparatesKindAuthorityAndDocument() {
        val tree = identity(SafSourceKind.TREE)
        val document = identity(SafSourceKind.DOCUMENT)
        val otherAuthority = identity(SafSourceKind.TREE, authority = "other")
        val otherDocument = identity(SafSourceKind.TREE, documentId = "other-root")

        assertNotEquals(SafSourceIds.create(tree), SafSourceIds.create(document))
        assertNotEquals(SafSourceIds.create(tree), SafSourceIds.create(otherAuthority))
        assertNotEquals(SafSourceIds.create(tree), SafSourceIds.create(otherDocument))
        assertEquals(SafSourceIds.create(tree), SafSourceIds.create(identity(SafSourceKind.TREE)))
    }

    @Test
    fun sourceIdentityFieldsCannotCollideThroughDelimiters() {
        val first = identity(SafSourceKind.TREE, authority = "a|b", documentId = "c")
        val second = identity(SafSourceKind.TREE, authority = "a", documentId = "b|c")

        assertNotEquals(SafSourceIds.create(first), SafSourceIds.create(second))
    }

    private fun identity(
        kind: SafSourceKind,
        authority: String = "documents",
        documentId: String = "root",
    ) = SafSourceIdentity(
        kind = kind,
        authority = authority,
        documentId = documentId,
        selectedUri = StorageUri("content://$authority/tree/$documentId"),
        rootUri = StorageUri("content://$authority/tree/$documentId/document/$documentId"),
    )
}
