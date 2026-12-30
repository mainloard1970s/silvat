package com.nexus.storage.saf

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import com.nexus.core.models.StorageUri

internal data class SafDocumentReference(
    val uri: Uri,
    val authority: String,
    val documentId: String,
)

/** Maps SAF URIs using DocumentsContract path APIs, never filesystem paths. */
internal class SafUriMapper {
    fun inspectSelected(uri: Uri): SafSourceIdentity {
        requireContentUri(uri)
        val authority = uri.authority!!
        return if (DocumentsContract.isTreeUri(uri) && uri.pathSegments.size == 2) {
            val documentId = DocumentsContract.getTreeDocumentId(uri).requireId()
            val rootUri = DocumentsContract.buildDocumentUriUsingTree(uri, documentId)
            SafSourceIdentity(
                kind = SafSourceKind.TREE,
                authority = authority,
                documentId = documentId,
                selectedUri = StorageUri(uri.toString()),
                rootUri = StorageUri(rootUri.toString()),
            )
        } else {
            val documentId = DocumentsContract.getDocumentId(uri).requireId()
            SafSourceIdentity(
                kind = SafSourceKind.DOCUMENT,
                authority = authority,
                documentId = documentId,
                selectedUri = StorageUri(uri.toString()),
                rootUri = StorageUri(uri.toString()),
            )
        }
    }

    fun inspectDocument(uri: Uri): SafDocumentReference {
        requireContentUri(uri)
        val documentId = DocumentsContract.getDocumentId(uri).requireId()
        return SafDocumentReference(uri, uri.authority!!, documentId)
    }

    fun documentUri(identity: SafSourceIdentity, documentId: String): Uri {
        val id = documentId.requireId()
        return if (identity.kind == SafSourceKind.TREE) {
            DocumentsContract.buildDocumentUriUsingTree(Uri.parse(identity.selectedUri.value), id)
        } else {
            DocumentsContract.buildDocumentUri(identity.authority, id)
        }
    }

    fun childDocumentsUri(identity: SafSourceIdentity, parentDocumentId: String): Uri {
        val id = parentDocumentId.requireId()
        return if (identity.kind == SafSourceKind.TREE) {
            DocumentsContract.buildChildDocumentsUriUsingTree(Uri.parse(identity.selectedUri.value), id)
        } else {
            DocumentsContract.buildChildDocumentsUri(identity.authority, id)
        }
    }

    private fun requireContentUri(uri: Uri) {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT) { "Expected a content URI" }
        require(!uri.authority.isNullOrBlank()) { "Content URI authority is required" }
    }

    private fun String.requireId(): String {
        require(isNotBlank()) { "Document ID must not be blank" }
        return this
    }
}
