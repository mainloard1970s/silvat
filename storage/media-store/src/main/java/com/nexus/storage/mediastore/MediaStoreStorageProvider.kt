package com.nexus.storage.mediastore

import android.annotation.TargetApi
import android.app.PendingIntent
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.BaseColumns
import android.provider.MediaStore
import com.nexus.core.models.CapabilityState
import com.nexus.core.models.FileCapabilities
import com.nexus.core.models.FileHandle
import com.nexus.core.models.FileMetadata
import com.nexus.core.models.StorageUri
import com.nexus.core.storageapi.AccessRequirement
import com.nexus.core.storageapi.DirectoryPage
import com.nexus.core.storageapi.ProviderOperation
import com.nexus.core.storageapi.StorageException
import com.nexus.core.storageapi.StorageInputStream
import com.nexus.core.storageapi.StorageOutputStream
import com.nexus.core.storageapi.StorageProvider
import com.nexus.core.storageapi.WriteMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** MediaStore-backed provider for app-authorized media collections. */
class MediaStoreStorageProvider internal constructor(
    private val backend: MediaStoreBackend,
    private val permissions: MediaStorePermissionManager,
    private val registry: MediaStoreSourceRegistry,
    private var resumeTokens: MediaStoreResumeToken,
    private val apiLevel: Int,
) : StorageProvider {
    constructor(context: Context) : this(
        AndroidMediaStoreBackend(context),
        MediaStorePermissionManager(context),
        MediaStoreSourceRegistry(),
        MediaStoreResumeToken(AndroidMediaStoreResumeTokenKeyProvider()),
        Build.VERSION.SDK_INT,
    )

    override val providerId: String = MEDIA_STORE_PROVIDER_ID
    override val supportedOperations: Set<ProviderOperation> =
        ProviderOperation.entries.toSet() - ProviderOperation.CREATE_DIRECTORY

    private val cursorMapper = MediaStoreCursorMapper()
    private val pendingWrites = ConcurrentHashMap.newKeySet<String>()
    private val itemProjection = if (apiLevel >= 29) {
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

    suspend fun registerSource(
        collection: MediaStoreCollection,
        volumeId: String? = null,
    ): MediaStoreSourceRegistration = withMediaStoreErrors(null, ProviderOperation.LIST_DIRECTORY) {
        val resolvedVolume = resolveVolume(volumeId)
        val uri = mediaStoreCollectionUri(collection, resolvedVolume, apiLevel)
        val registration = MediaStoreSourceRegistration(
            sourceId = MediaStoreSourceIds.create(collection, resolvedVolume),
            collection = collection,
            volumeId = resolvedVolume,
            uri = StorageUri(uri.toString()),
        )
        registry.register(ResolvedMediaStoreSource(registration, uri))
    }

    fun sources(): List<MediaStoreSourceRegistration> = registry.sources()

    internal fun unregisterSource(sourceId: String) {
        registry.remove(sourceId)
    }

    suspend fun rootHandle(sourceId: String): FileHandle =
        withMediaStoreErrors(null, ProviderOperation.CHECK_ACCESSIBILITY) {
            rootHandle(requireSource(sourceId))
        }

    suspend fun permissionState(
        collection: MediaStoreCollection,
        operation: MediaStoreOperation = MediaStoreOperation.READ,
    ): MediaStorePermissionState = withMediaStoreErrors(null, ProviderOperation.QUERY_METADATA) {
        withContext(Dispatchers.IO) { permissions.state(collection, operation) }
    }

    /** Returns the platform consent intent when one is required, or null when already authorized. */
    suspend fun requestConsent(
        handle: FileHandle,
        operation: ProviderOperation = ProviderOperation.WRITE,
    ): PendingIntent? = withMediaStoreErrors(handle, operation) {
        val resolved = resolveHandle(handle)
        requireItem(resolved)
        if (apiLevel < 30) throw UnsupportedOperationException("Consent requests require API 30")
        withContext(Dispatchers.IO) {
            if (operation == ProviderOperation.DELETE) {
                backend.createDeleteRequest(listOf(resolved.uri))
            } else {
                backend.createWriteRequest(listOf(resolved.uri))
            }
        }
    }

    override suspend fun queryMetadata(handle: FileHandle): FileMetadata =
        withMediaStoreErrors(handle, ProviderOperation.QUERY_METADATA) {
            val resolved = resolveHandle(handle)
            requireRead(resolved, ProviderOperation.QUERY_METADATA)
            if (resolved.id == null) {
                rootMetadata(resolved.handle)
            } else {
                val snapshot = querySnapshot(resolved)
                val mappedHandle = handleForItem(
                    resolved.source,
                    snapshot.id ?: throw StorageException.InvalidHandle(
                        handle,
                        "MediaStore row is missing _ID",
                    ),
                )
                MediaStoreMetadataMapper.toMetadata(
                    mappedHandle,
                    snapshot,
                    CapabilityState.SUPPORTED,
                )
            }
        }

    override fun listDirectory(
        directory: FileHandle,
        pageSize: Int,
        pageToken: String?,
    ): Flow<DirectoryPage> = flow {
        require(pageSize > 0) { "pageSize must be positive" }
        withMediaStoreErrors(directory, ProviderOperation.LIST_DIRECTORY) {
            val resolved = resolveHandle(directory)
            if (resolved.id != null || !directory.isDirectory) {
                throw StorageException.InvalidHandle(directory, "Expected a MediaStore collection")
            }
            val initialAccess = requireRead(resolved, ProviderOperation.LIST_DIRECTORY)
            val directoryKey = MediaStoreSourceIds.directoryKey(
                resolved.source.registration.collection,
                resolved.source.registration.volumeId,
            )
            val offset = resumeTokens.decode(
                pageToken,
                resolved.source.registration.sourceId,
                directoryKey,
            )
            val selection = if (apiLevel >= 29) {
                "${MediaStore.MediaColumns.IS_PENDING} = 0"
            } else {
                null
            }
            val rows = openMediaStoreResource {
                backend.query(
                    resolved.uri,
                    itemProjection,
                    selection,
                    null,
                    "${BaseColumns._ID} ASC",
                )
            } ?: throw StorageException.ProviderUnavailable(MEDIA_STORE_PROVIDER_ID, directory)
            var failure: Throwable? = null
            try {
                val count = withContext(Dispatchers.IO) { rows.count }
                if (offset >= count) {
                    emit(DirectoryPage(emptyList()))
                } else {
                    var current = offset
                    while (current < count) {
                        val currentAccess = requireRead(resolved, ProviderOperation.LIST_DIRECTORY)
                        if (initialAccess.status == MediaStorePermissionStatus.GRANTED &&
                            currentAccess.status == MediaStorePermissionStatus.SELECTED_ONLY
                        ) {
                            throw StorageException.PermissionRevoked(
                                directory,
                                AccessRequirement.GrantPermission,
                                IOException("MediaStore access narrowed during pagination"),
                            )
                        }
                        val page = withContext(Dispatchers.IO) {
                            val items = mutableListOf<FileMetadata>()
                            while (items.size < pageSize && current < count) {
                                if (!rows.moveToPosition(current)) {
                                    throw StorageException.UnknownFailure(
                                        directory,
                                        IOException("Unable to position MediaStore cursor"),
                                    )
                                }
                                val snapshot = cursorMapper.snapshot(rows)
                                val id = cursorMapper.requiredId(rows)
                                if (apiLevel >= 29 && snapshot.isPending != false) {
                                    throw StorageException.UnknownFailure(
                                        directory,
                                        IOException("MediaStore returned a pending or unknown item in a public listing"),
                                    )
                                }
                                val handle = handleForItem(resolved.source, id)
                                items += MediaStoreMetadataMapper.toMetadata(
                                    handle,
                                    snapshot,
                                    CapabilityState.SUPPORTED,
                                )
                                current++
                            }
                            items
                        }
                        val nextToken = if (current < count) {
                            resumeTokens.encode(
                                resolved.source.registration.sourceId,
                                directoryKey,
                                current,
                            )
                        } else {
                            null
                        }
                        emit(DirectoryPage(page, nextToken))
                    }
                }
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                closeMediaStoreResource(rows, failure)
            }
        }
    }

    override suspend fun openRead(handle: FileHandle): StorageInputStream =
        withMediaStoreErrors(handle, ProviderOperation.READ) {
            val resolved = resolveHandle(handle)
            requireItem(resolved)
            requireRead(resolved, ProviderOperation.READ)
            val snapshot = querySnapshot(resolved)
            if (apiLevel >= 29 && snapshot.isPending != false) {
                throw StorageException.InvalidHandle(handle, "Pending or unknown MediaStore items are not readable")
            }
            val input = openMediaStoreResource { backend.openInputStream(resolved.uri) }
                ?: throw StorageException.ReadFailure(
                    handle,
                    IOException("MediaStore returned a null input stream"),
                )
            MediaStoreInputStream(resolved.handle, input)
        }

    override suspend fun openWrite(handle: FileHandle, mode: WriteMode): StorageOutputStream =
        withMediaStoreErrors(handle, ProviderOperation.WRITE) {
            val resolved = resolveHandle(handle)
            requireItem(resolved)
            val key = resolved.handle.identityKey
            val pending = pendingWrites.contains(key)
            if (pending) {
                val snapshot = querySnapshot(resolved)
                if (snapshot.isPending != true) {
                    pendingWrites.remove(key)
                    throw StorageException.InvalidHandle(handle, "Pending MediaStore write is no longer pending")
                }
            } else {
                requireMutation(resolved, ProviderOperation.WRITE)
                val snapshot = querySnapshot(resolved)
                if (apiLevel >= 29 && snapshot.isPending != false) {
                    throw StorageException.PermissionDenied(
                        handle,
                        AccessRequirement.CompleteUserAction("Pending or unknown MediaStore item belongs to another writer"),
                    )
                }
            }
            val output = openMediaStoreResource {
                backend.openOutputStream(resolved.uri, mode.toMediaStoreMode())
            } ?: throw StorageException.WriteFailure(
                handle,
                IOException("MediaStore returned a null output stream"),
            )
            if (pending) {
                MediaStoreOutputStream(
                    handle = resolved.handle,
                    delegate = output,
                    onPublish = { publishPending(resolved) },
                    onCleanup = { cleanupPending(resolved) },
                )
            } else {
                MediaStoreOutputStream(resolved.handle, output)
            }
        }

    override suspend fun createFile(
        parent: FileHandle,
        displayName: String,
        mimeType: String?,
    ): FileHandle = withMediaStoreErrors(parent, ProviderOperation.CREATE_FILE) {
        val resolved = resolveHandle(parent)
        if (resolved.id != null || !parent.isDirectory) {
            throw StorageException.InvalidHandle(parent, "MediaStore items cannot have children")
        }
        requireCreate(resolved, ProviderOperation.CREATE_FILE)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, MediaStoreInputValidator.displayName(displayName))
            put(MediaStore.MediaColumns.MIME_TYPE, MediaStoreInputValidator.mimeType(mimeType))
            if (apiLevel >= 29) put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        var insertedUri: Uri? = null
        var createdHandle: FileHandle? = null
        val item = try {
            withContext(Dispatchers.IO) {
                insertedUri = backend.insert(resolved.uri, values)
                currentCoroutineContext().ensureActive()
            }
            val newUri = insertedUri ?: throw StorageException.WriteFailure(
                parent,
                IOException("MediaStore returned no created item URI"),
            )
            val created = handleForItemUri(resolved.source, newUri)
            createdHandle = created
            val snapshot = querySnapshot(resolveHandle(created))
            if (apiLevel >= 29 && snapshot.isPending != true) {
                throw StorageException.WriteFailure(
                    created,
                    IOException("MediaStore created item is not pending"),
                )
            }
            if (apiLevel >= 29) pendingWrites += created.identityKey
            created
        } catch (error: Throwable) {
            val newUri = insertedUri
            if (newUri != null) {
                try {
                    withContext(Dispatchers.IO + NonCancellable) {
                        cleanupFailedCreate(newUri, createdHandle)
                    }
                } catch (cleanupFailure: Throwable) {
                    if (cleanupFailure !== error) error.addSuppressed(cleanupFailure)
                }
            }
            throw error
        }
        item
    }

    override suspend fun rename(handle: FileHandle, newDisplayName: String): FileHandle =
        withMediaStoreErrors(handle, ProviderOperation.RENAME) {
            val resolved = resolveHandle(handle)
            requireItem(resolved)
            if (pendingWrites.contains(resolved.handle.identityKey)) {
                throw StorageException.InvalidHandle(handle, "Publish or cancel the pending write before renaming")
            }
            requireMutation(resolved, ProviderOperation.RENAME)
            val snapshot = querySnapshot(resolved)
            if (apiLevel >= 29 && snapshot.isPending != false) {
                throw StorageException.InvalidHandle(handle, "Pending or unknown MediaStore items cannot be renamed")
            }
            val name = MediaStoreInputValidator.displayName(newDisplayName)
            val updated = withContext(Dispatchers.IO) {
                backend.update(
                    resolved.uri,
                    ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name) },
                    null,
                    null,
                )
            }
            if (updated <= 0) {
                throw StorageException.WriteFailure(handle, IOException("MediaStore rejected rename"))
            }
            val verified = querySnapshot(resolved)
            if (verified.displayName != name) {
                throw StorageException.WriteFailure(
                    handle,
                    IOException("MediaStore rename verification failed"),
                )
            }
            resolved.handle
        }

    override suspend fun delete(handle: FileHandle): Unit =
        withMediaStoreErrors(handle, ProviderOperation.DELETE) {
            val resolved = resolveHandle(handle)
            requireItem(resolved)
            val key = resolved.handle.identityKey
            if (pendingWrites.contains(key)) {
                cleanupPending(resolved)
                return@withMediaStoreErrors
            }
            requireMutation(resolved, ProviderOperation.DELETE)
            val snapshot = querySnapshot(resolved)
            if (apiLevel >= 29 && snapshot.isPending != false) {
                throw StorageException.PermissionDenied(
                    handle,
                    AccessRequirement.CompleteUserAction("Pending or unknown MediaStore item belongs to another writer"),
                )
            }
            val deleted = withContext(Dispatchers.IO) { backend.delete(resolved.uri, null, null) }
            if (deleted <= 0) {
                throw StorageException.WriteFailure(handle, IOException("MediaStore rejected delete"))
            }
            val stillExists = try {
                querySnapshot(resolved, nullCursorAsNotFound = true)
                true
            } catch (error: StorageException.NotFound) {
                false
            }
            if (stillExists) {
                throw StorageException.WriteFailure(
                    handle,
                    IOException("MediaStore item still exists after delete"),
                )
            }
        }

    override suspend fun checkAccessibility(handle: FileHandle) {
        withMediaStoreErrors(handle, ProviderOperation.CHECK_ACCESSIBILITY) {
            val resolved = resolveHandle(handle)
            requireRead(resolved, ProviderOperation.CHECK_ACCESSIBILITY)
            if (resolved.id != null) querySnapshot(resolved)
        }
    }

    private suspend fun resolveVolume(volumeId: String?): String? {
        if (apiLevel < 29) {
            if (volumeId != null) {
                throw StorageException.InvalidHandle(null, "Volume IDs require API 29")
            }
            return null
        }
        val volumes = withContext(Dispatchers.IO) { backend.externalVolumeNames() }
        val primaryVolume = primaryMediaStoreVolume()
        val selected = volumeId ?: when {
            volumes.contains(primaryVolume) -> primaryVolume
            volumes.size == 1 -> volumes.single()
            else -> null
        } ?: throw StorageException.InvalidHandle(
            null,
            "volumeId is required when multiple MediaStore volumes are available",
        )
        if (selected !in volumes) {
            throw StorageException.InvalidHandle(null, "Unknown MediaStore volume: $selected")
        }
        return selected
    }

    @TargetApi(29)
    private fun primaryMediaStoreVolume(): String = MediaStore.VOLUME_EXTERNAL_PRIMARY

    private fun requireSource(sourceId: String): ResolvedMediaStoreSource =
        registry.source(sourceId)
            ?: throw StorageException.InvalidHandle(null, "Unknown MediaStore source")

    private fun rootHandle(source: ResolvedMediaStoreSource): FileHandle = FileHandle(
        sourceId = source.registration.sourceId,
        uri = source.registration.uri,
        providerId = MEDIA_STORE_PROVIDER_ID,
        documentId = null,
        volumeId = source.registration.volumeId,
        isDirectory = true,
    )

    private fun handleForItem(source: ResolvedMediaStoreSource, id: Long): FileHandle = FileHandle(
        sourceId = source.registration.sourceId,
        uri = StorageUri(mediaStoreItemUri(source.uri, id).toString()),
        providerId = MEDIA_STORE_PROVIDER_ID,
        documentId = id.toString(),
        volumeId = source.registration.volumeId,
        isDirectory = false,
    )

    private fun handleForItemUri(source: ResolvedMediaStoreSource, uri: Uri): FileHandle {
        val id = ContentUris.parseId(uri)
        val expected = mediaStoreItemUri(source.uri, id)
        if (uri != expected) throw IllegalArgumentException("MediaStore returned an unexpected item URI")
        return handleForItem(source, id)
    }

    private fun resolveHandle(handle: FileHandle): ResolvedMediaStoreHandle {
        if (handle.providerId != MEDIA_STORE_PROVIDER_ID) {
            throw StorageException.InvalidHandle(handle, "Handle belongs to another provider")
        }
        val source = requireSource(handle.sourceId)
        if (handle.volumeId != source.registration.volumeId) {
            throw StorageException.InvalidHandle(handle, "MediaStore volume does not match the source")
        }
        val id = handle.documentId?.let { value ->
            value.toLongOrNull()?.takeIf { it >= 0 && it.toString() == value }
                ?: throw StorageException.InvalidHandle(handle, "Invalid MediaStore numeric ID")
        }
        val expectedUri = if (id == null) source.uri else mediaStoreItemUri(source.uri, id)
        if (handle.uri.value != expectedUri.toString() || handle.isDirectory != (id == null)) {
            throw StorageException.InvalidHandle(handle, "MediaStore URI does not match its identity")
        }
        return ResolvedMediaStoreHandle(source, handle, expectedUri, id)
    }

    private fun requireItem(resolved: ResolvedMediaStoreHandle) {
        if (resolved.id == null) {
            throw StorageException.InvalidHandle(resolved.handle, "Expected a MediaStore item")
        }
    }

    private suspend fun requireRead(
        resolved: ResolvedMediaStoreHandle,
        operation: ProviderOperation,
    ): MediaStorePermissionState {
        val state = withContext(Dispatchers.IO) {
            permissions.state(resolved.source.registration.collection, MediaStoreOperation.READ)
        }
        when (state.status) {
            MediaStorePermissionStatus.GRANTED,
            MediaStorePermissionStatus.SELECTED_ONLY,
            -> Unit
            MediaStorePermissionStatus.REVOKED -> throw StorageException.PermissionRevoked(
                resolved.handle,
                state.requirement ?: AccessRequirement.GrantPermission,
            )
            MediaStorePermissionStatus.DENIED -> throw StorageException.PermissionDenied(
                resolved.handle,
                state.requirement ?: AccessRequirement.GrantPermission,
            )
            MediaStorePermissionStatus.USER_APPROVAL_REQUIRED -> throw StorageException.PermissionDenied(
                resolved.handle,
                state.requirement ?: AccessRequirement.CompleteUserAction("MediaStore approval required"),
            )
            MediaStorePermissionStatus.UNSUPPORTED -> throw StorageException.UnsupportedOperation(
                operation,
                resolved.handle,
            )
        }
        return state
    }

    private suspend fun requireCreate(
        resolved: ResolvedMediaStoreHandle,
        operation: ProviderOperation,
    ) {
        val state = withContext(Dispatchers.IO) {
            permissions.state(resolved.source.registration.collection, MediaStoreOperation.CREATE)
        }
        when (state.status) {
            MediaStorePermissionStatus.GRANTED -> return
            MediaStorePermissionStatus.REVOKED -> throw StorageException.PermissionRevoked(
                resolved.handle,
                state.requirement ?: AccessRequirement.GrantPermission,
            )
            MediaStorePermissionStatus.UNSUPPORTED -> throw StorageException.UnsupportedOperation(
                operation,
                resolved.handle,
            )
            else -> throw StorageException.PermissionDenied(
                resolved.handle,
                state.requirement ?: AccessRequirement.GrantPermission,
            )
        }
    }

    private suspend fun requireMutation(
        resolved: ResolvedMediaStoreHandle,
        operation: ProviderOperation,
    ) {
        if (apiLevel >= 30) {
            val intent = withContext(Dispatchers.IO) {
                if (operation == ProviderOperation.DELETE) {
                    backend.createDeleteRequest(listOf(resolved.uri))
                } else {
                    backend.createWriteRequest(listOf(resolved.uri))
                }
            }
            if (intent != null) {
                throw StorageException.PermissionDenied(
                    resolved.handle,
                    AccessRequirement.CompleteUserAction(
                        "Approve the MediaStore request and retry the operation",
                    ),
                    IOException("MediaStore user consent is required"),
                )
            }
            return
        }
        val state = withContext(Dispatchers.IO) {
            permissions.state(
                resolved.source.registration.collection,
                if (operation == ProviderOperation.DELETE) {
                    MediaStoreOperation.DELETE
                } else {
                    MediaStoreOperation.MODIFY
                },
            )
        }
        if (state.status == MediaStorePermissionStatus.GRANTED) return
        if (state.status == MediaStorePermissionStatus.REVOKED) {
            throw StorageException.PermissionRevoked(
                resolved.handle,
                state.requirement ?: AccessRequirement.GrantPermission,
            )
        }
        if (state.status == MediaStorePermissionStatus.UNSUPPORTED) {
            throw StorageException.UnsupportedOperation(operation, resolved.handle)
        }
        throw StorageException.PermissionDenied(
            resolved.handle,
            state.requirement ?: AccessRequirement.GrantPermission,
        )
    }

    private suspend fun querySnapshot(
        resolved: ResolvedMediaStoreHandle,
        nullCursorAsNotFound: Boolean = false,
    ): MediaStoreItemSnapshot = withContext(Dispatchers.IO) {
        try {
            val cursor = openMediaStoreResource {
                backend.query(resolved.uri, itemProjection, null, null, null)
            }
            if (cursor == null) {
                if (nullCursorAsNotFound) throw notFound(resolved.handle)
                throw StorageException.ProviderUnavailable(MEDIA_STORE_PROVIDER_ID, resolved.handle)
            }
            cursor.use { rows ->
                if (!rows.moveToFirst()) throw notFound(resolved.handle)
                val snapshot = cursorMapper.snapshot(rows)
                val id = cursorMapper.requiredId(rows)
                if (resolved.id != id) {
                    throw StorageException.InvalidHandle(
                        resolved.handle,
                        "MediaStore returned a different item ID",
                    )
                }
                snapshot
            }
        } catch (error: FileNotFoundException) {
            throw notFound(resolved.handle, error)
        }
    }

    private fun notFound(handle: FileHandle?, cause: Throwable? = null): StorageException =
        handle?.let { StorageException.NotFound(it, cause) }
            ?: StorageException.InvalidHandle(null, "MediaStore item not found", cause)

    private fun rootMetadata(handle: FileHandle): FileMetadata = FileMetadata(
        handle = handle,
        displayName = null,
        mimeType = null,
        sizeBytes = null,
        lastModifiedEpochMillis = null,
        createdEpochMillis = null,
        capabilities = FileCapabilities(read = CapabilityState.SUPPORTED),
    )

    private suspend fun publishPending(resolved: ResolvedMediaStoreHandle) {
        val updated = withContext(Dispatchers.IO) {
            backend.update(
                resolved.uri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null,
                null,
            )
        }
        if (updated <= 0) {
            throw StorageException.WriteFailure(
                resolved.handle,
                IOException("MediaStore could not publish the pending item"),
            )
        }
        val snapshot = querySnapshot(resolved)
        if (snapshot.isPending != false) {
            throw StorageException.WriteFailure(
                resolved.handle,
                IOException("MediaStore item is not published after write completion"),
            )
        }
        pendingWrites.remove(resolved.handle.identityKey)
    }

    private suspend fun cleanupFailedCreate(uri: Uri, handle: FileHandle?) {
        if (apiLevel >= 29) {
            if (handle != null) cleanupPending(resolveHandle(handle))
        } else {
            backend.delete(uri, null, null)
        }
    }

    private suspend fun cleanupPending(resolved: ResolvedMediaStoreHandle) {
        try {
            val snapshot = querySnapshot(resolved, nullCursorAsNotFound = true)
            if (snapshot.isPending != true) {
                throw IOException("Refusing to delete a MediaStore item that is not pending")
            }
            val deleted = withContext(Dispatchers.IO) { backend.delete(resolved.uri, null, null) }
            if (deleted <= 0) throw IOException("MediaStore could not clean up the pending item")
            val stillExists = try {
                querySnapshot(resolved, nullCursorAsNotFound = true)
                true
            } catch (error: StorageException.NotFound) {
                false
            }
            if (stillExists) throw IOException("MediaStore pending item still exists after cleanup")
            pendingWrites.remove(resolved.handle.identityKey)
        } catch (error: StorageException.NotFound) {
            pendingWrites.remove(resolved.handle.identityKey)
        }
    }

    private fun WriteMode.toMediaStoreMode(): String = when (this) {
        WriteMode.REPLACE -> "w"
        WriteMode.APPEND -> "wa"
    }

    private data class ResolvedMediaStoreHandle(
        val source: ResolvedMediaStoreSource,
        val handle: FileHandle,
        val uri: Uri,
        val id: Long?,
    )
}
