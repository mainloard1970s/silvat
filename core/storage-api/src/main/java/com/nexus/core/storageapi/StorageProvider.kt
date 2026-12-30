package com.nexus.core.storageapi

import com.nexus.core.models.FileHandle
import com.nexus.core.models.FileMetadata
import kotlinx.coroutines.flow.Flow

const val DEFAULT_DIRECTORY_PAGE_SIZE: Int = 100

enum class ProviderOperation {
    QUERY_METADATA,
    LIST_DIRECTORY,
    READ,
    WRITE,
    CREATE_FILE,
    CREATE_DIRECTORY,
    RENAME,
    DELETE,
    CHECK_ACCESSIBILITY,
}

/**
 * Provider-independent storage contract.
 *
 * Implement only the operations in [supportedOperations]. Optional operations have default
 * implementations that throw [StorageException.UnsupportedOperation], so a provider is not
 * forced to implement capabilities it does not have. All suspending work must be cancellable
 * and must not perform blocking I/O on the caller's main thread.
 */
interface StorageProvider {
    val providerId: String
    val supportedOperations: Set<ProviderOperation>

    suspend fun queryMetadata(handle: FileHandle): FileMetadata

    /**
     * Streams directory pages in order. Pass [pageToken] and [DirectoryPage.nextPageToken] to
     * resume an earlier listing; tokens are opaque and valid only for the same provider, source,
     * directory, and provider authentication key.
     */
    fun listDirectory(
        directory: FileHandle,
        pageSize: Int = DEFAULT_DIRECTORY_PAGE_SIZE,
        pageToken: String? = null,
    ): Flow<DirectoryPage>

    suspend fun openRead(handle: FileHandle): StorageInputStream

    /** Backward-compatible replace write. New callers should choose [WriteMode] explicitly. */
    suspend fun openWrite(handle: FileHandle): StorageOutputStream =
        openWrite(handle, WriteMode.REPLACE)

    /**
     * Opens a streaming write with explicit destination semantics. [WriteMode.REPLACE] may
     * truncate existing content; [WriteMode.APPEND] appends. Neither mode is atomic.
     */
    suspend fun openWrite(handle: FileHandle, mode: WriteMode): StorageOutputStream =
        throw StorageException.UnsupportedOperation(ProviderOperation.WRITE, handle)

    suspend fun createFile(
        parent: FileHandle,
        displayName: String,
        mimeType: String? = null,
    ): FileHandle = throw StorageException.UnsupportedOperation(ProviderOperation.CREATE_FILE, parent)

    suspend fun createDirectory(parent: FileHandle, displayName: String): FileHandle =
        throw StorageException.UnsupportedOperation(ProviderOperation.CREATE_DIRECTORY, parent)

    suspend fun rename(handle: FileHandle, newDisplayName: String): FileHandle =
        throw StorageException.UnsupportedOperation(ProviderOperation.RENAME, handle)

    suspend fun delete(handle: FileHandle): Unit =
        throw StorageException.UnsupportedOperation(ProviderOperation.DELETE, handle)

    /** Returns normally when accessible; otherwise throws a typed [StorageException]. */
    suspend fun checkAccessibility(handle: FileHandle) {
        queryMetadata(handle)
    }
}
