package com.nexus.storage.saf

import android.net.Uri
import android.provider.DocumentsContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SafUriMapperTest {
    private val authority = "com.nexus.test.documents"
    private val mapper = SafUriMapper()

    @Test
    fun treeUriMapsToTreeRootDocumentNotTreeItself() {
        val treeUri = DocumentsContract.buildTreeDocumentUri(authority, "root")

        val identity = mapper.inspectSelected(treeUri)

        assertEquals(SafSourceKind.TREE, identity.kind)
        assertEquals("root", identity.documentId)
        assertEquals(
            DocumentsContract.buildDocumentUriUsingTree(treeUri, "root").toString(),
            identity.rootUri.value,
        )
        assertNotEquals(treeUri.toString(), identity.rootUri.value)
        assertEquals(identity, mapper.inspectSelected(treeUri))
    }

    @Test
    fun documentUriAndTreeAwareChildrenAreMapped() {
        val documentUri = DocumentsContract.buildDocumentUri(authority, "file")
        val document = mapper.inspectSelected(documentUri)
        assertEquals(SafSourceKind.DOCUMENT, document.kind)
        assertEquals(documentUri.toString(), document.rootUri.value)

        val treeUri = DocumentsContract.buildTreeDocumentUri(authority, "root")
        val tree = mapper.inspectSelected(treeUri)
        assertEquals(
            DocumentsContract.buildDocumentUriUsingTree(treeUri, "child"),
            mapper.documentUri(tree, "child"),
        )
        assertEquals(
            DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, "root"),
            mapper.childDocumentsUri(tree, "root"),
        )
    }

    @Test
    fun malformedAndNonContentUrisAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            mapper.inspectSelected(Uri.parse("content://$authority/not-document"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            mapper.inspectSelected(Uri.parse("file:///tmp/file"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            mapper.inspectDocument(DocumentsContract.buildTreeDocumentUri(authority, "root"))
        }
    }
}
