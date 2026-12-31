package com.nexus.storage.mediastore

import android.database.sqlite.SQLiteFullException
import com.nexus.core.models.FileHandle
import com.nexus.core.storageapi.AccessRequirement
import com.nexus.core.storageapi.ProviderOperation
import com.nexus.core.storageapi.StorageException
import java.io.FileNotFoundException
import java.io.IOException

internal object MediaStoreErrorMapper {
    fun map(throwable: Throwable, handle: FileHandle?, operation: ProviderOperation): StorageException {
        if (throwable is StorageException) return throwable
        return when (throwable) {
            is MediaStoreResumeTokenKeyException -> StorageException.ProviderUnavailable(
                MEDIA_STORE_PROVIDER_ID,
                handle,
                throwable,
            )
            is SQLiteFullException -> StorageException.InsufficientSpace(handle, cause = throwable)
            is SecurityException -> StorageException.PermissionDenied(
                handle,
                if (operation.isReadOperation() || operation == ProviderOperation.CREATE_FILE ||
                    operation == ProviderOperation.CREATE_DIRECTORY
                ) {
                    AccessRequirement.GrantPermission
                } else {
                    AccessRequirement.CompleteUserAction(
                        "MediaStore permission or user approval is required",
                    )
                },
                throwable,
            )
            is FileNotFoundException -> handle?.let { StorageException.NotFound(it, throwable) }
                ?: StorageException.InvalidHandle(null, "MediaStore item not found", throwable)
            is IOException -> if (operation.isWriteOperation()) {
                StorageException.WriteFailure(handle, throwable)
            } else {
                StorageException.ReadFailure(handle, throwable)
            }
            is IllegalArgumentException -> StorageException.InvalidHandle(
                handle,
                throwable.message ?: "Invalid MediaStore URI",
                throwable,
            )
            is UnsupportedOperationException -> StorageException.UnsupportedOperation(
                operation,
                handle,
                throwable,
            )
            else -> StorageException.UnknownFailure(handle, throwable)
        }
    }

    private fun ProviderOperation.isReadOperation(): Boolean = this == ProviderOperation.READ ||
        this == ProviderOperation.QUERY_METADATA ||
        this == ProviderOperation.LIST_DIRECTORY ||
        this == ProviderOperation.CHECK_ACCESSIBILITY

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
