package com.nexus.storage.saf

import android.os.RemoteException
import com.nexus.core.models.FileHandle
import com.nexus.core.storageapi.ProviderOperation
import com.nexus.core.storageapi.StorageException
import kotlinx.coroutines.CancellationException

internal const val SAF_PROVIDER_ID = "saf"

internal suspend inline fun <T> withSafErrors(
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
        throw mapSafError(error, handle, operation)
    }
}

internal fun mapSafError(
    throwable: Throwable,
    handle: FileHandle?,
    operation: ProviderOperation,
): StorageException {
    val remote = generateSequence(throwable) { it.cause }
        .filterIsInstance<RemoteException>()
        .firstOrNull()
    if (remote != null) return StorageException.ProviderUnavailable(SAF_PROVIDER_ID, handle, remote)
    return SafErrorMapper.map(throwable, handle, operation)
}
