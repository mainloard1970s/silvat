package com.nexus.storage.saf

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Real SAF provider backed by ContentResolver and DocumentsContract.
 *
 * Tree grants are restricted to their root and descendants. Individual document grants are
 * restricted to that exact document; they do not implicitly grant access to children.
 */
class SafStorageProvider(
    context: Context,
    private val permissions: SafPermissionManager = SafPermissionManager(context),
) : StorageProvider {
    override val providerId: String = SAF_PROVIDER_ID
    override val supportedOperations: Set<ProviderOperation> = ProviderOperation.entries.toSet()

    private val resolver = context.applicationContext.contentResolver
    private val mapper = permissions.uriMapper
    private val cursorMapper = SafCursorMapper()
    private var resumeTokens: SafResumeToken = SafResumeToken(SafAndroidResumeTokenKeyProvider())

    internal constructor(
        context: Context,
        permissions: SafPermissionManager,
        resumeTokens: SafResumeToken,
    ) : this(context, permissions) {
        this.resumeTokens = resumeTokens
    }

    suspend fun rootHandle(sourceId: String): FileHandle = withSafErrors(
        null,
        ProviderOperation.CHECK_ACCESSIBILITY,
    ) {
        val registration = permissions.registration(sourceId)
            ?: throw StorageException.InvalidHandle(null, "Unknown SAF source")
        val identity = permissions.identity(sourceId)
            ?: throw StorageException.InvalidHandle(null, "Unknown SAF source identity")
        requireSourceModes(registration, identity, null, null)
        val reference = mapper.inspectDocument(Uri.parse(identity.rootUri.value))
        if (identity.kind == SafSourceKind.TREE) {
            handleFor(registration, reference, isDirectory = true)
        } else {
            val provisional = handleFor(registration, reference, isDirectory = false)
            val snapshot = querySnapshot(reference.uri, provisional)
            provisional.copy(isDirectory = snapshot.isDirectory ?: provisional.isDirectory)
        }
    }

    override suspend fun queryMetadata(handle: FileHandle): FileMetadata =
        withSafErrors(handle, ProviderOperation.QUERY_METADATA) {
            val resolved = resolveHandle(handle, SafGrantMode.READ, ProviderOperation.QUERY_METADATA)
            val snapshot = querySnapshot(resolved.reference.uri, handle)
            snapshot.documentId?.let { providerId ->
                if (providerId != resolved.reference.documentId) {
                    throw StorageException.InvalidHandle(handle, "Provider returned a different document ID")
                }
            }
            val mappedHandle = handleFor(
                resolved.registration,
                resolved.reference,
                snapshot.isDirectory ?: handle.isDirectory,
            )
            SafMetadataMapper.toMetadata(mappedHandle, snapshot, canRead = true)
        }

    override fun listDirectory(
        directory: FileHandle,
        pageSize: Int,
        pageToken: String?,
    ): Flow<DirectoryPage> = flow {
        require(pageSize > 0) { "pageSize must be positive" }
        withSafErrors(directory, ProviderOperation.LIST_DIRECTORY) {
            val resolved = resolveHandle(directory, SafGrantMode.READ, ProviderOperation.LIST_DIRECTORY)
            val snapshot = querySnapshot(resolved.reference.uri, directory)
            val isDirectory = snapshot.isDirectory ?: directory.isDirectory
            if (!isDirectory) throw StorageException.InvalidHandle(directory, "Expected a directory")
            if (resolved.registration.kind == SafSourceKind.DOCUMENT) {
                throw StorageException.PermissionDenied(
                    directory,
                    AccessRequirement.ReauthorizeUri(resolved.registration.selectedUri),
                )
            }
            val offset = resumeTokens.decode(
                pageToken,
                resolved.registration.sourceId,
                resolved.reference.documentId,
            )
            val childrenUri = mapper.childDocumentsUri(
                resolved.identity,
                resolved.reference.documentId,
            )
            val rows = openSafResource {
                resolver.query(childrenUri, DOCUMENT_PROJECTION, Bundle(), null)
            } ?: throw StorageException.ProviderUnavailable(SAF_PROVIDER_ID, directory)
            try {
                val count = withContext(Dispatchers.IO) { rows.count }
                if (offset >= count) {
                    emit(DirectoryPage(emptyList()))
                } else {
                    var current = offset
                    while (current < count) {
                        val page = withContext(Dispatchers.IO) {
                            val items = mutableListOf<FileMetadata>()
                            while (items.size < pageSize && current < count) {
                                if (!rows.moveToPosition(current)) {
                                    throw StorageException.UnknownFailure(
                                        directory,
                                        IOException("Unable to position SAF cursor"),
                                    )
                                }
                                val row = cursorMapper.snapshot(rows)
                                val childId = cursorMapper.requiredDocumentId(rows)
                                row.documentId?.let { providerId ->
                                    if (providerId != childId) {
                                        throw StorageException.InvalidHandle(
                                            directory,
                                            "Provider returned inconsistent document IDs",
                                        )
                                    }
                                }
                                val childDirectory = row.isDirectory
                                    ?: throw StorageException.UnknownFailure(
                                        directory,
                                        IOException("Provider did not report child MIME type"),
                                    )
                                val childReference = SafDocumentReference(
                                    uri = mapper.documentUri(resolved.identity, childId),
                                    authority = resolved.identity.authority,
                                    documentId = childId,
                                )
                                val childHandle = handleFor(
                                    resolved.registration,
                                    childReference,
                                    childDirectory,
                                )
                                items += SafMetadataMapper.toMetadata(childHandle, row, canRead = true)
                                current++
                            }
                            items
                        }
                        val nextToken = if (current < count) {
                            resumeTokens.encode(
                                resolved.registration.sourceId,
                                resolved.reference.documentId,
                                current,
                            )
                        } else {
                            null
                        }
                        emit(DirectoryPage(page, nextToken))
                    }
                }
            } finally {
                withContext(Dispatchers.IO + NonCancellable) { rows.close() }
            }
        }
    }

    override suspend fun openRead(handle: FileHandle): StorageInputStream =
        withSafErrors(handle, ProviderOperation.READ) {
            val resolved = resolveHandle(handle, SafGrantMode.READ, ProviderOperation.READ)
            val snapshot = querySnapshot(resolved.reference.uri, handle)
            val isDirectory = snapshot.isDirectory ?: handle.isDirectory
            if (isDirectory) throw StorageException.InvalidHandle(handle, "Cannot read a directory")
            val input = openSafResource {
                resolver.openInputStream(resolved.reference.uri)
            } ?: throw StorageException.ReadFailure(
                handle,
                IOException("SAF provider returned a null input stream"),
            )
            SafStorageInputStream(handle, input)
        }

    /** [WriteMode.REPLACE] uses SAF mode `w`; [WriteMode.APPEND] uses `wa`. Neither is atomic. */
    override suspend fun openWrite(handle: FileHandle, mode: WriteMode): StorageOutputStream =
        withSafErrors(handle, ProviderOperation.WRITE) {
            val resolved = resolveHandle(handle, SafGrantMode.WRITE, ProviderOperation.WRITE)
            val snapshot = querySnapshot(resolved.reference.uri, handle)
            val isDirectory = snapshot.isDirectory ?: handle.isDirectory
            if (isDirectory) throw StorageException.InvalidHandle(handle, "Cannot write a directory")
            ensureCapability(snapshot, ProviderOperation.WRITE, handle)
            val output = openSafResource {
                resolver.openOutputStream(resolved.reference.uri, mode.toSafMode())
            } ?: throw StorageException.WriteFailure(
                handle,
                IOException("SAF provider returned a null output stream"),
            )
            SafStorageOutputStream(handle, output)
        }

    override suspend fun createFile(
        parent: FileHandle,
        displayName: String,
        mimeType: String?,
    ): FileHandle = createDocument(
        parent,
        displayName,
        mimeType,
        isDirectory = false,
        operation = ProviderOperation.CREATE_FILE,
    )

    override suspend fun createDirectory(parent: FileHandle, displayName: String): FileHandle =
        createDocument(
            parent,
            displayName,
            Document.MIME_TYPE_DIR,
            isDirectory = true,
            operation = ProviderOperation.CREATE_DIRECTORY,
        )

    override suspend fun rename(handle: FileHandle, newDisplayName: String): FileHandle =
        withSafErrors(handle, ProviderOperation.RENAME) {
            val resolved = resolveHandle(handle, SafGrantMode.WRITE, ProviderOperation.RENAME)
            val snapshot = querySnapshot(resolved.reference.uri, handle)
            ensureCapability(snapshot, ProviderOperation.RENAME, handle)
            val name = SafInputValidator.displayName(newDisplayName)
            val newUri = withContext(Dispatchers.IO) {
                DocumentsContract.renameDocument(resolver, resolved.reference.uri, name)
            } ?: throw StorageException.WriteFailure(
                handle,
                IOException("SAF provider rejected rename"),
            )
            val reference = normalizeReference(resolved, mapper.inspectDocument(newUri))
            val isDirectory = snapshot.isDirectory ?: handle.isDirectory
            val provisional = handleFor(resolved.registration, reference, isDirectory)
            val verified = try {
                resolveHandle(provisional, null, ProviderOperation.RENAME)
            } catch (error: StorageException.PermissionDenied) {
                if (resolved.registration.kind == SafSourceKind.DOCUMENT &&
                    reference.documentId != resolved.identity.documentId
                ) {
                    throw StorageException.PermissionDenied(
                        provisional,
                        AccessRequirement.ReauthorizeUri(provisional.uri),
                        IOException("Rename returned a new document ID; reauthorize the new document URI"),
                    )
                }
                throw error
            }
            querySnapshot(verified.reference.uri, provisional)
            handleFor(verified.registration, verified.reference, isDirectory)
        }

    override suspend fun delete(handle: FileHandle): Unit = withSafErrors(handle, ProviderOperation.DELETE) {
        val resolved = resolveHandle(handle, SafGrantMode.WRITE, ProviderOperation.DELETE)
        val snapshot = querySnapshot(resolved.reference.uri, handle)
        ensureCapability(snapshot, ProviderOperation.DELETE, handle)
        val deleted = withContext(Dispatchers.IO) {
            DocumentsContract.deleteDocument(resolver, resolved.reference.uri)
        }
        if (!deleted) {
            throw StorageException.WriteFailure(
                handle,
                IOException("SAF provider rejected delete"),
            )
        }
        val stillExists = try {
            querySnapshot(resolved.reference.uri, handle, nullCursorAsNotFound = true)
            true
        } catch (error: StorageException.NotFound) {
            false
        }
        if (stillExists) {
            throw StorageException.WriteFailure(
                handle,
                IOException("Document still exists after SAF delete"),
            )
        }
    }

    override suspend fun checkAccessibility(handle: FileHandle) {
        withSafErrors(handle, ProviderOperation.CHECK_ACCESSIBILITY) {
            val resolved = resolveHandle(handle, null, ProviderOperation.CHECK_ACCESSIBILITY)
            querySnapshot(resolved.reference.uri, handle)
        }
    }

    private suspend fun createDocument(
        parent: FileHandle,
        displayName: String,
        mimeType: String?,
        isDirectory: Boolean,
        operation: ProviderOperation,
    ): FileHandle = withSafErrors(parent, operation) {
        val resolved = resolveHandle(parent, SafGrantMode.WRITE, operation)
        if (resolved.registration.kind == SafSourceKind.DOCUMENT) {
            throw StorageException.PermissionDenied(
                parent,
                AccessRequirement.ReauthorizeUri(resolved.registration.selectedUri),
            )
        }
        val parentSnapshot = querySnapshot(resolved.reference.uri, parent)
        val parentIsDirectory = parentSnapshot.isDirectory ?: parent.isDirectory
        if (!parentIsDirectory) throw StorageException.InvalidHandle(parent, "Parent is not a directory")
        ensureCapability(parentSnapshot, operation, parent)
        val name = SafInputValidator.displayName(displayName)
        val type = SafInputValidator.mimeType(if (isDirectory) Document.MIME_TYPE_DIR else mimeType)
        val newUri = withContext(Dispatchers.IO) {
            DocumentsContract.createDocument(resolver, resolved.reference.uri, type, name)
        } ?: throw StorageException.WriteFailure(
            parent,
            IOException("SAF provider returned no created document URI"),
        )
        val reference = normalizeReference(resolved, mapper.inspectDocument(newUri))
        val provisional = handleFor(resolved.registration, reference, isDirectory)
        val verified = resolveHandle(provisional, null, operation)
        val createdSnapshot = querySnapshot(verified.reference.uri, provisional)
        createdSnapshot.documentId?.let { providerId ->
            if (providerId != verified.reference.documentId) {
                throw StorageException.InvalidHandle(
                    provisional,
                    "Provider returned a different document ID after create",
                )
            }
        }
        val actualDirectory = createdSnapshot.isDirectory ?: isDirectory
        if (actualDirectory != isDirectory) {
            throw StorageException.WriteFailure(
                parent,
                IOException("Created document type did not match the request"),
            )
        }
        handleFor(verified.registration, verified.reference, actualDirectory)
    }

    private suspend fun resolveHandle(
        handle: FileHandle,
        requiredMode: SafGrantMode?,
        operation: ProviderOperation,
    ): ResolvedSafDocument = withSafErrors(handle, operation) {
        if (handle.providerId != SAF_PROVIDER_ID) {
            throw StorageException.InvalidHandle(handle, "Handle belongs to another provider")
        }
        val registration = permissions.registration(handle.sourceId)
            ?: throw StorageException.InvalidHandle(handle, "Unknown SAF source")
        val identity = permissions.identity(handle.sourceId)
            ?: throw StorageException.InvalidHandle(handle, "Unknown SAF source identity")
        val inspected = mapper.inspectDocument(Uri.parse(handle.uri.value))
        if (inspected.authority != identity.authority) {
            throw StorageException.InvalidHandle(handle, "Document authority does not match the source")
        }
        if (handle.documentId != null && handle.documentId != inspected.documentId) {
            throw StorageException.InvalidHandle(handle, "Document ID does not match the URI")
        }
        val reference = when (registration.kind) {
            SafSourceKind.TREE -> inspected.copy(
                uri = mapper.documentUri(identity, inspected.documentId),
            )
            SafSourceKind.DOCUMENT -> inspected.copy(uri = Uri.parse(identity.rootUri.value))
        }
        when (registration.kind) {
            SafSourceKind.TREE -> {
                val isRoot = reference.documentId == identity.documentId
                if (!isRoot) {
                    val isChild = if (Build.VERSION.SDK_INT >= 29) {
                        withContext(Dispatchers.IO) {
                            DocumentsContract.isChildDocument(
                                resolver,
                                Uri.parse(identity.rootUri.value),
                                reference.uri,
                            )
                        }
                    } else {
                        false
                    }
                    if (!isChild) {
                        throw StorageException.PermissionDenied(
                            handle,
                            AccessRequirement.ReauthorizeUri(registration.selectedUri),
                        )
                    }
                }
            }
            SafSourceKind.DOCUMENT -> {
                if (reference.documentId != identity.documentId) {
                    throw StorageException.PermissionDenied(
                        handle,
                        AccessRequirement.ReauthorizeUri(registration.selectedUri),
                    )
                }
            }
        }
        requireSourceModes(registration, identity, handle, requiredMode)
        ResolvedSafDocument(registration, identity, reference)
    }

    private suspend fun requireSourceModes(
        registration: SafSourceRegistration,
        identity: SafSourceIdentity,
        handle: FileHandle?,
        requiredMode: SafGrantMode?,
    ) {
        if (requiredMode != null && requiredMode !in registration.grantedModes) {
            throw StorageException.PermissionDenied(handle, AccessRequirement.GrantPermission)
        }
        if (!registration.persisted) return
        val persistedModes = withContext(Dispatchers.IO) { permissions.persistedModes(identity) }
        if (persistedModes == null || (requiredMode == null && persistedModes.isEmpty())) {
            throw StorageException.PermissionRevoked(
                handle,
                AccessRequirement.ReauthorizeUri(registration.selectedUri),
            )
        }
        if (requiredMode != null && requiredMode !in persistedModes) {
            throw StorageException.PermissionDenied(handle, AccessRequirement.GrantPermission)
        }
    }

    private suspend fun querySnapshot(
        uri: Uri,
        handle: FileHandle?,
        nullCursorAsNotFound: Boolean = false,
    ): SafDocumentSnapshot = withContext(Dispatchers.IO) {
        try {
            val cursor = openSafResource {
                resolver.query(uri, DOCUMENT_PROJECTION, Bundle(), null)
            }
            if (cursor == null) {
                if (nullCursorAsNotFound) throw notFound(handle)
                throw StorageException.ProviderUnavailable(SAF_PROVIDER_ID, handle)
            }
            cursor.use { rows ->
                if (!rows.moveToFirst()) throw notFound(handle)
                cursorMapper.snapshot(rows)
            }
        } catch (error: FileNotFoundException) {
            throw notFound(handle, error)
        }
    }

    private fun notFound(handle: FileHandle?, cause: Throwable? = null): StorageException = handle?.let {
        StorageException.NotFound(it, cause)
    } ?: StorageException.InvalidHandle(null, "Document not found", cause)

    private fun ensureCapability(
        snapshot: SafDocumentSnapshot,
        operation: ProviderOperation,
        handle: FileHandle,
    ) {
        val flags = snapshot.capabilityFlags ?: return
        val supported = when (operation) {
            ProviderOperation.WRITE -> flags.writeSupported
            ProviderOperation.RENAME -> flags.renameSupported
            ProviderOperation.DELETE -> flags.deleteSupported
            ProviderOperation.CREATE_FILE, ProviderOperation.CREATE_DIRECTORY -> flags.createSupported
            else -> return
        }
        if (!supported) throw StorageException.UnsupportedOperation(operation, handle)
    }

    private fun normalizeReference(
        resolved: ResolvedSafDocument,
        reference: SafDocumentReference,
    ): SafDocumentReference {
        if (resolved.registration.kind != SafSourceKind.TREE ||
            reference.authority != resolved.identity.authority
        ) {
            return reference
        }
        val treeUri = mapper.documentUri(resolved.identity, reference.documentId)
        return if (reference.uri == treeUri) reference else reference.copy(uri = treeUri)
    }

    private fun handleFor(
        registration: SafSourceRegistration,
        reference: SafDocumentReference,
        isDirectory: Boolean,
    ): FileHandle = FileHandle(
        sourceId = registration.sourceId,
        uri = StorageUri(reference.uri.toString()),
        providerId = SAF_PROVIDER_ID,
        documentId = reference.documentId,
        volumeId = null,
        isDirectory = isDirectory,
    )

    private fun WriteMode.toSafMode(): String = when (this) {
        WriteMode.REPLACE -> "w"
        WriteMode.APPEND -> "wa"
    }

    private data class ResolvedSafDocument(
        val registration: SafSourceRegistration,
        val identity: SafSourceIdentity,
        val reference: SafDocumentReference,
    )

    private companion object {
        val DOCUMENT_PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
        )
    }
}
