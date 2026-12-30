package com.nexus.storage.mediastore

import android.os.RemoteException
import com.nexus.core.models.FileHandle
import com.nexus.core.storageapi.ProviderOperation
import com.nexus.core.storageapi.StorageException
import kotlinx.coroutines.CancellationException

internal const val MEDIA_STORE_PROVIDER_ID = "media-store"

internal suspend inline fun <T> withMediaStoreErrors(
    handle: FileHandle?,
    operation: ProviderOperation,
    crossinline block: suspend () -> T,
): T {
    try {
        return block()
    } catch (error: StorageException) {
        throw error
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        throw mapMediaStoreError(error, handle, operation)
    }
}

internal fun mapMediaStoreError(
    throwable: Throwable,
    handle: FileHandle?,
    operation: ProviderOperation,
): StorageException {
    val remote = generateSequence(throwable) { it.cause }
        .filterIsInstance<RemoteException>()
        .firstOrNull()
    if (remote != null) {
        return StorageException.ProviderUnavailable(MEDIA_STORE_PROVIDER_ID, handle, remote)
    }
    return MediaStoreErrorMapper.map(throwable, handle, operation)
}
