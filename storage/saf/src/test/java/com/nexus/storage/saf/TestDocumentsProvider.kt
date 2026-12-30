package com.nexus.storage.saf

import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsProvider
import java.io.File
import java.io.FileNotFoundException

/** Robolectric-only DocumentsProvider with real cursor and parcel-file-descriptor behavior. */
class TestDocumentsProvider : DocumentsProvider() {
    data class Node(
        var id: String,
        var parentId: String?,
        var name: String?,
        var mimeType: String?,
        val directory: Boolean,
        var flags: Int?,
        val file: File,
        var lastModified: Long = 1_000L,
    )

    private val nodes = linkedMapOf<String, Node>()
    private var nextId = 1

    var exposeCapabilityFlags = true
    var renameReturnsNewId = false
    var returnNullStream = false
    var childQueryCount = 0
        private set

    override fun onCreate(): Boolean {
        val rootFile = File(requireNotNull(context).cacheDir, "root").apply { mkdirs() }
        nodes["root"] = Node(
            id = "root",
            parentId = null,
            name = "root",
            mimeType = Document.MIME_TYPE_DIR,
            directory = true,
            flags = defaultDirectoryFlags,
            file = rootFile,
        )
        return true
    }

    fun addFile(parentId: String, name: String, mimeType: String = "text/plain", flags: Int? = defaultFileFlags): String =
        addNode(parentId, name, mimeType, directory = false, flags).id

    fun addDirectory(parentId: String, name: String, flags: Int? = defaultDirectoryFlags): String =
        addNode(parentId, name, Document.MIME_TYPE_DIR, directory = true, flags).id

    fun readContent(documentId: String): String = nodes.getValue(documentId).file.readText()

    fun addExternalFile(name: String): String {
        val id = "doc-${nextId++}"
        val file = File(requireNotNull(context).cacheDir, id).apply { createNewFile() }
        nodes[id] = Node(id, null, name, "text/plain", false, defaultFileFlags, file)
        return id
    }

    override fun queryRoots(projection: Array<out String>?): MatrixCursor =
        MatrixCursor(projection ?: arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID))

    override fun queryDocument(documentId: String, projection: Array<out String>?): MatrixCursor {
        val node = nodes[documentId] ?: return MatrixCursor(projection ?: DEFAULT_PROJECTION)
        return cursorFor(node, projection)
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?,
    ): MatrixCursor {
        childQueryCount++
        val parent = nodes[parentDocumentId] ?: throw FileNotFoundException(parentDocumentId)
        if (!parent.directory) throw FileNotFoundException(parentDocumentId)
        val cursor = MatrixCursor(projection ?: DEFAULT_PROJECTION)
        nodes.values.filter { it.parentId == parentDocumentId }
            .sortedBy { it.name ?: it.id }
            .forEach { cursor.addRow(rowFor(it, projection)) }
        return cursor
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor? {
        if (returnNullStream) return null
        val node = nodes[documentId] ?: throw FileNotFoundException(documentId)
        if (node.directory) throw FileNotFoundException("Cannot open directory")
        return ParcelFileDescriptor.open(node.file, ParcelFileDescriptor.parseMode(mode))
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val parent = nodes[parentDocumentId] ?: throw FileNotFoundException(parentDocumentId)
        if (!parent.directory) throw FileNotFoundException(parentDocumentId)
        return addNode(parentDocumentId, displayName, mimeType, mimeType == Document.MIME_TYPE_DIR, defaultFlags(mimeType)).id
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        val node = nodes[documentId] ?: throw FileNotFoundException(documentId)
        node.name = displayName
        if (!renameReturnsNewId) return documentId
        val newId = "renamed-${node.id}"
        nodes.remove(documentId)
        node.id = newId
        nodes[newId] = node
        nodes.values.filter { it.parentId == documentId }.forEach { it.parentId = newId }
        return newId
    }

    override fun deleteDocument(documentId: String) {
        val node = nodes.remove(documentId) ?: throw FileNotFoundException(documentId)
        node.file.deleteRecursively()
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        var current: Node? = nodes[documentId] ?: return true
        while (current != null) {
            val parent = current.parentId ?: return false
            if (parent == parentDocumentId) return true
            current = nodes[parent]
        }
        return false
    }

    private fun addNode(
        parentId: String,
        name: String,
        mimeType: String,
        directory: Boolean,
        flags: Int?,
    ): Node {
        val parent = nodes[parentId] ?: throw FileNotFoundException(parentId)
        if (!parent.directory) throw FileNotFoundException(parentId)
        val id = "doc-${nextId++}"
        val file = File(requireNotNull(context).cacheDir, id).apply {
            if (directory) mkdirs() else createNewFile()
        }
        val node = Node(id, parentId, name, mimeType, directory, flags, file)
        nodes[id] = node
        return node
    }

    private fun cursorFor(node: Node, projection: Array<out String>?): MatrixCursor {
        val cursor = MatrixCursor(projection ?: DEFAULT_PROJECTION)
        cursor.addRow(rowFor(node, projection))
        return cursor
    }

    private fun rowFor(node: Node, projection: Array<out String>?): List<Any?> {
        val columns = projection ?: DEFAULT_PROJECTION
        return columns.map { column ->
            when (column) {
                Document.COLUMN_DOCUMENT_ID -> node.id
                Document.COLUMN_DISPLAY_NAME -> node.name
                Document.COLUMN_MIME_TYPE -> node.mimeType
                Document.COLUMN_SIZE -> if (node.directory) null else node.file.length()
                Document.COLUMN_LAST_MODIFIED -> node.lastModified
                Document.COLUMN_FLAGS -> if (exposeCapabilityFlags) node.flags else null
                else -> null
            }
        }
    }

    private fun defaultFlags(mimeType: String): Int? = if (mimeType == Document.MIME_TYPE_DIR) {
        defaultDirectoryFlags
    } else {
        defaultFileFlags
    }

    private companion object {
        val DEFAULT_PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
        )
        const val defaultFileFlags: Int = Document.FLAG_SUPPORTS_WRITE or
            Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME
        const val defaultDirectoryFlags: Int = Document.FLAG_DIR_SUPPORTS_CREATE or
            Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE or
            Document.FLAG_SUPPORTS_RENAME
    }
}
