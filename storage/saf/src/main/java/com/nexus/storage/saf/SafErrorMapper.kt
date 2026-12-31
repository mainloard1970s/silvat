package com.nexus.storage.saf

import com.nexus.core.models.FileHandle
import com.nexus.core.storageapi.AccessRequirement
import com.nexus.core.storageapi.ProviderOperation
import com.nexus.core.storageapi.StorageException
import java.io.FileNotFoundException
import java.io.IOException

internal object SafErrorMapper {
    fun map(throwable: Throwable, handle: FileHandle?, operation: ProviderOperation): StorageException {
        if (throwable is StorageException) return throwable
        return when (throwable) {
            is SafResumeTokenKeyException -> StorageException.ProviderUnavailable(
                SAF_PROVIDER_ID,
                handle,
                throwable,
            )
            is SecurityException -> StorageException.PermissionDenied(
                handle,
                AccessRequirement.GrantPermission,
                throwable,
            )
            is FileNotFoundException -> handle?.let { StorageException.NotFound(it, throwable) }
                ?: StorageException.InvalidHandle(null, "Document not found", throwable)
            is IOException -> if (operation.isWriteOperation()) {
                StorageException.WriteFailure(handle, throwable)
            } else {
                StorageException.ReadFailure(handle, throwable)
            }
            is IllegalArgumentException -> StorageException.InvalidHandle(
                handle,
                throwable.message ?: "Invalid SAF URI",
                throwable,
            )
            else -> StorageException.UnknownFailure(handle, throwable)
        }
    }

    private fun ProviderOperation.isWriteOperation(): Boolean = when (this) {
        ProviderOperation.WRITE,
        ProviderOperation.CREATE_FILE,
        ProviderOperation.CREATE_DIRECTORY,
        ProviderOperation.RENAME,
        ProviderOperation.DELETE,
        -> true
        else -> false
    }
}
