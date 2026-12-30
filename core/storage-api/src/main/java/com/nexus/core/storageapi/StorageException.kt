package com.nexus.core.storageapi

import com.nexus.core.models.FileHandle

/**
 * Typed storage failure contract. Raw provider exceptions are preserved as [cause] where safe
 * but are never the only error contract. Coroutine cancellation must remain a
 * [kotlinx.coroutines.CancellationException]; [OperationCancelled] is reserved for
 * provider-reported operation cancellation and must not replace coroutine cancellation.
 */
sealed class StorageException(
    val handle: FileHandle?,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause) {
    class NotFound(handle: FileHandle, cause: Throwable? = null) :
        StorageException(handle, "Storage item not found: ${handle.uri.value}", cause)

    class PermissionDenied(
        handle: FileHandle?,
        val requirement: AccessRequirement? = null,
        cause: Throwable? = null,
    ) : StorageException(handle, "Permission denied for storage operation", cause)

    class PermissionRevoked(
        handle: FileHandle?,
        val requirement: AccessRequirement? = null,
        cause: Throwable? = null,
    ) : StorageException(handle, "Permission was revoked for storage operation", cause)

    class UnsupportedOperation(
        val operation: ProviderOperation,
        handle: FileHandle? = null,
        cause: Throwable? = null,
    ) : StorageException(handle, "Operation is not supported: $operation", cause)

    class AlreadyExists(handle: FileHandle, cause: Throwable? = null) :
        StorageException(handle, "Storage item already exists: ${handle.uri.value}", cause)

    class InvalidHandle(
        handle: FileHandle?,
        val reason: String,
        cause: Throwable? = null,
    ) : StorageException(handle, "Invalid storage handle: $reason", cause)

    class InsufficientSpace(
        handle: FileHandle?,
        val requestedBytes: Long? = null,
        cause: Throwable? = null,
    ) : StorageException(handle, "Insufficient storage space", cause)

    class ReadFailure(handle: FileHandle?, cause: Throwable? = null) :
        StorageException(handle, "Storage read failed", cause)

    class WriteFailure(handle: FileHandle?, cause: Throwable? = null) :
        StorageException(handle, "Storage write failed", cause)

    class ProviderUnavailable(
        val providerId: String,
        handle: FileHandle? = null,
        cause: Throwable? = null,
    ) : StorageException(handle, "Storage provider is unavailable: $providerId", cause)

    class OperationCancelled(handle: FileHandle?, cause: Throwable? = null) :
        StorageException(handle, "Storage operation was cancelled", cause)

    class UnknownFailure(handle: FileHandle?, cause: Throwable? = null) :
        StorageException(handle, "Unknown storage failure", cause)
}
