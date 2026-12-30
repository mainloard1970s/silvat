package com.nexus.storage.saf

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.Closeable

/** Acquires a closeable resource and closes it if cancellation wins during acquisition. */
internal suspend fun <T : Closeable> openSafResource(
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
