package com.nexus.storage.mediastore

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.Closeable

internal suspend fun closeMediaStoreResource(resource: Closeable, failure: Throwable?) {
    try {
        withContext(Dispatchers.IO + NonCancellable) { resource.close() }
    } catch (closeFailure: Throwable) {
        if (failure == null) throw closeFailure
        if (failure !== closeFailure) failure.addSuppressed(closeFailure)
    }
}

internal suspend fun <T : Closeable> openMediaStoreResource(
    open: suspend () -> T?,
): T? {
    var resource: T? = null
    try {
        withContext(Dispatchers.IO) {
            resource = open()
            currentCoroutineContext().ensureActive()
        }
    } catch (error: Throwable) {
        val opened = resource
        if (opened != null) {
            try {
                withContext(Dispatchers.IO + NonCancellable) { opened.close() }
            } catch (closeFailure: Throwable) {
                if (opened !== closeFailure) error.addSuppressed(closeFailure)
            }
        }
        throw error
    }
    return resource
}
