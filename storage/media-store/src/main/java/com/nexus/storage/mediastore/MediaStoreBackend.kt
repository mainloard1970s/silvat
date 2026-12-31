package com.nexus.storage.mediastore

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.app.PendingIntent
import android.os.Build
import android.provider.MediaStore
import java.io.InputStream
import java.io.OutputStream

internal interface MediaStoreBackend {
    fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
    ): Cursor?

    fun openInputStream(uri: Uri): InputStream?
    fun openOutputStream(uri: Uri, mode: String): OutputStream?
    fun insert(uri: Uri, values: ContentValues): Uri?
    fun update(uri: Uri, values: ContentValues, selection: String?, selectionArgs: Array<String>?): Int
    fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int
    fun createWriteRequest(uris: List<Uri>): PendingIntent?
    fun createDeleteRequest(uris: List<Uri>): PendingIntent?
    fun externalVolumeNames(): Set<String>
}

internal class AndroidMediaStoreBackend(
    context: Context,
) : MediaStoreBackend {
    private val resolver = context.applicationContext.contentResolver
    private val appContext = context.applicationContext

    override fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
    ): Cursor? = resolver.query(uri, projection, selection, selectionArgs, sortOrder)

    override fun openInputStream(uri: Uri): InputStream? = resolver.openInputStream(uri)

    override fun openOutputStream(uri: Uri, mode: String): OutputStream? =
        resolver.openOutputStream(uri, mode)

    override fun insert(uri: Uri, values: ContentValues): Uri? = resolver.insert(uri, values)

    override fun update(
        uri: Uri,
        values: ContentValues,
        selection: String?,
        selectionArgs: Array<String>?,
    ): Int = resolver.update(uri, values, selection, selectionArgs)

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int =
        resolver.delete(uri, selection, selectionArgs)

    override fun createWriteRequest(uris: List<Uri>): PendingIntent? {
        if (Build.VERSION.SDK_INT < 30) throw UnsupportedOperationException("Write requests require API 30")
        return MediaStore.createWriteRequest(resolver, uris)
    }

    override fun createDeleteRequest(uris: List<Uri>): PendingIntent? {
        if (Build.VERSION.SDK_INT < 30) throw UnsupportedOperationException("Delete requests require API 30")
        return MediaStore.createDeleteRequest(resolver, uris)
    }

    override fun externalVolumeNames(): Set<String> =
        if (Build.VERSION.SDK_INT >= 29) MediaStore.getExternalVolumeNames(appContext) else emptySet()
}
