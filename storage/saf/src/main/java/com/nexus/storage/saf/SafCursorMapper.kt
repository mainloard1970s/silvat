package com.nexus.storage.saf

import android.database.Cursor
import android.provider.DocumentsContract.Document

internal class SafCursorMapper {
    fun snapshot(cursor: Cursor): SafDocumentSnapshot {
        val flags = cursor.intColumn(Document.COLUMN_FLAGS)
        val mimeType = cursor.stringColumn(Document.COLUMN_MIME_TYPE)
        return SafDocumentSnapshot(
            documentId = cursor.stringColumn(Document.COLUMN_DOCUMENT_ID),
            displayName = cursor.stringColumn(Document.COLUMN_DISPLAY_NAME),
            mimeType = mimeType,
            sizeBytes = cursor.longColumn(Document.COLUMN_SIZE),
            lastModifiedEpochMillis = cursor.longColumn(Document.COLUMN_LAST_MODIFIED),
            isDirectory = mimeType?.let { it == Document.MIME_TYPE_DIR },
            capabilityFlags = flags?.let {
                SafCapabilityFlags(
                    writeSupported = it and Document.FLAG_SUPPORTS_WRITE != 0,
                    deleteSupported = it and Document.FLAG_SUPPORTS_DELETE != 0,
                    renameSupported = it and Document.FLAG_SUPPORTS_RENAME != 0,
                    createSupported = it and Document.FLAG_DIR_SUPPORTS_CREATE != 0,
                )
            },
        )
    }

    fun requiredDocumentId(cursor: Cursor): String = cursor.stringColumn(Document.COLUMN_DOCUMENT_ID)
        ?.takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("Provider row is missing a document ID")

    private fun Cursor.stringColumn(column: String): String? {
        val index = getColumnIndex(column)
        if (index < 0 || isNull(index)) return null
        return getString(index)?.takeIf { it.isNotBlank() }
    }

    private fun Cursor.longColumn(column: String): Long? {
        val index = getColumnIndex(column)
        if (index < 0 || isNull(index)) return null
        return getLong(index)
    }

    private fun Cursor.intColumn(column: String): Int? {
        val index = getColumnIndex(column)
        if (index < 0 || isNull(index)) return null
        return getInt(index)
    }
}
