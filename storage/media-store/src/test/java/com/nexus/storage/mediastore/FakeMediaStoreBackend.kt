package com.nexus.storage.mediastore

import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.MatrixCursor
import android.net.Uri
import android.provider.BaseColumns
import android.provider.MediaStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

internal class FakeMediaStoreBackend(
    context: Context,
    private val apiLevel: Int,
    private val volumes: Set<String> = setOf("external_primary", "secondary"),
) : MediaStoreBackend {
    data class Row(
        val collectionUri: Uri,
        val uri: Uri,
        val id: Long,
        var displayName: String?,
        var mimeType: String?,
        var sizeBytes: Long?,
        var dateModifiedSeconds: Long?,
        var dateAddedSeconds: Long?,
        var pending: Boolean?,
        var content: ByteArray,
    )

    private val rows = linkedMapOf<Uri, Row>()
    private val collections = mutableSetOf<Uri>()
    private var nextId = 1L

    var queryCount = 0
        private set
    var lastSelection: String? = null
        private set
    var lastSortOrder: String? = null
        private set
    var writeConsentRequired = false
    var deleteConsentRequired = false
    var nullInputStreams = false
    var nullOutputStreams = false
    var writeFailure: IOException? = null
    var flushFailure: IOException? = null
    var closeFailure: IOException? = null
    var insertFailure: IOException? = null
    var updateFailure: IOException? = null
    var deleteFailure: IOException? = null
    var queryFailuresRemaining = 0
    var publishInsertedItems = false

    private val consentIntent by lazy {
        PendingIntent.getBroadcast(context, 0, Intent(), PendingIntent.FLAG_IMMUTABLE)
    }

    fun addItem(
        collectionUri: Uri,
        id: Long,
        name: String,
        mimeType: String = "image/jpeg",
        content: ByteArray = ByteArray(0),
        pending: Boolean? = false,
        displayName: String? = name,
        sizeBytes: Long? = content.size.toLong(),
        dateModifiedSeconds: Long? = 1L,
        dateAddedSeconds: Long? = 1L,
    ): Uri {
        collections += collectionUri
        val itemUri = mediaStoreItemUri(collectionUri, id)
        rows[itemUri] = Row(
            collectionUri = collectionUri,
            uri = itemUri,
            id = id,
            displayName = displayName,
            mimeType = mimeType,
            sizeBytes = sizeBytes,
            dateModifiedSeconds = dateModifiedSeconds,
            dateAddedSeconds = dateAddedSeconds,
            pending = if (apiLevel >= 29) pending else null,
            content = content,
        )
        return itemUri
    }

    fun contentOf(uri: Uri): String = rows.getValue(uri).content.toString(Charsets.UTF_8)
    fun pendingOf(uri: Uri): Boolean? = rows.getValue(uri).pending
    fun exists(uri: Uri): Boolean = rows.containsKey(uri)
    fun itemCount(): Int = rows.size

    override fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
    ): MatrixCursor {
        queryCount++
        lastSelection = selection
        lastSortOrder = sortOrder
        if (queryFailuresRemaining > 0) {
            queryFailuresRemaining--
            throw IOException("query failed")
        }
        val columns = projection ?: defaultProjection()
        val isCollection = uri in collections || uri.pathSegments.lastOrNull()?.toLongOrNull() == null
        val cursor = MatrixCursor(columns)
        if (isCollection) {
            val selected = rows.values.filter { row ->
                row.collectionUri == uri &&
                    (selection == null || !selection.contains(MediaStore.MediaColumns.IS_PENDING) ||
                        row.pending == false)
            }
            val ordered = if (sortOrder == null) selected else selected.sortedBy { it.id }
            ordered.forEach { cursor.addRow(rowValues(it, columns)) }
        } else {
            rows[uri]?.let { cursor.addRow(rowValues(it, columns)) }
        }
        return cursor
    }

    override fun openInputStream(uri: Uri): InputStream? {
        if (nullInputStreams) return null
        val row = rows[uri] ?: throw FileNotFoundException(uri.toString())
        return ByteArrayInputStream(row.content)
    }

    override fun openOutputStream(uri: Uri, mode: String): OutputStream? {
        if (nullOutputStreams) return null
        val row = rows[uri] ?: throw FileNotFoundException(uri.toString())
        return FakeOutputStream(row, mode)
    }

    override fun insert(uri: Uri, values: ContentValues): Uri? {
        insertFailure?.let { throw it }
        collections += uri
        val id = nextId++
        val itemUri = mediaStoreItemUri(uri, id)
        val pending = if (apiLevel >= 29) {
            if (publishInsertedItems) false else values.getAsInteger(MediaStore.MediaColumns.IS_PENDING) == 1
        } else {
            null
        }
        rows[itemUri] = Row(
            collectionUri = uri,
            uri = itemUri,
            id = id,
            displayName = values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME),
            mimeType = values.getAsString(MediaStore.MediaColumns.MIME_TYPE),
            sizeBytes = 0L,
            dateModifiedSeconds = 1L,
            dateAddedSeconds = 1L,
            pending = pending,
            content = ByteArray(0),
        )
        return itemUri
    }

    override fun update(
        uri: Uri,
        values: ContentValues,
        selection: String?,
        selectionArgs: Array<String>?,
    ): Int {
        updateFailure?.let { throw it }
        val row = rows[uri] ?: return 0
        values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)?.let { row.displayName = it }
        if (values.containsKey(MediaStore.MediaColumns.IS_PENDING)) {
            row.pending = values.getAsInteger(MediaStore.MediaColumns.IS_PENDING) == 1
        }
        row.dateModifiedSeconds = 2L
        return 1
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int {
        deleteFailure?.let { throw it }
        return if (rows.remove(uri) != null) 1 else 0
    }

    override fun createWriteRequest(uris: List<Uri>): PendingIntent? =
        if (writeConsentRequired) consentIntent else null

    override fun createDeleteRequest(uris: List<Uri>): PendingIntent? =
        if (deleteConsentRequired) consentIntent else null

    override fun externalVolumeNames(): Set<String> = volumes

    private fun defaultProjection(): Array<String> = if (apiLevel >= 29) {
        arrayOf(
            BaseColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.IS_PENDING,
        )
    } else {
        arrayOf(
            BaseColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.DATE_ADDED,
        )
    }

    private fun rowValues(row: Row, columns: Array<String>): List<Any?> = columns.map { column ->
        when (column) {
            BaseColumns._ID -> row.id
            MediaStore.MediaColumns.DISPLAY_NAME -> row.displayName
            MediaStore.MediaColumns.MIME_TYPE -> row.mimeType
            MediaStore.MediaColumns.SIZE -> row.sizeBytes
            MediaStore.MediaColumns.DATE_MODIFIED -> row.dateModifiedSeconds
            MediaStore.MediaColumns.DATE_ADDED -> row.dateAddedSeconds
            MediaStore.MediaColumns.IS_PENDING -> row.pending?.let { if (it) 1 else 0 }
            else -> null
        }
    }

    private inner class FakeOutputStream(
        private val row: Row,
        mode: String,
    ) : OutputStream() {
        private val buffer = ByteArrayOutputStream().apply {
            if (mode == "wa") row.content.let { write(it) }
        }
        private var closed = false

        override fun write(value: Int) {
            writeFailure?.let { throw it }
            buffer.write(value)
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            writeFailure?.let { throw it }
            this.buffer.write(buffer, offset, length)
        }

        override fun flush() {
            flushFailure?.let { throw it }
        }

        override fun close() {
            if (closed) return
            closed = true
            closeFailure?.let { throw it }
            row.content = buffer.toByteArray()
            row.sizeBytes = row.content.size.toLong()
        }
    }
}
