package com.nexus.storage.mediastore

import com.nexus.core.models.FileHandle
import com.nexus.core.storageapi.ProviderOperation
import com.nexus.core.storageapi.StorageException
import com.nexus.core.storageapi.StorageInputStream
import com.nexus.core.storageapi.StorageOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

internal class MediaStoreInputStream(
    private val handle: FileHandle,
    private val delegate: InputStream,
) : StorageInputStream {
    private val closed = AtomicBoolean(false)
    private val closeMutex = Mutex()

    @Volatile
    private var closeFailure: Throwable? = null

    override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        requireRegion(buffer, offset, length)
        ensureOpen()
        if (length == 0) return 0
        return withMediaStoreErrors(handle, ProviderOperation.READ) {
            withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                val count = delegate.read(buffer, offset, length)
                currentCoroutineContext().ensureActive()
                count
            }
        }
    }

    override suspend fun close() {
        withContext(Dispatchers.IO + NonCancellable) {
            closeMutex.withLock {
                if (closed.get()) {
                    closeFailure?.let { throw it }
                    return@withLock
                }
                closed.set(true)
                try {
                    delegate.close()
                } catch (error: CancellationException) {
                    closeFailure = error
                    throw error
                } catch (error: Throwable) {
                    val failure = mapMediaStoreError(error, handle, ProviderOperation.READ)
                    closeFailure = failure
                    throw failure
                }
            }
        }
    }

    private fun ensureOpen() {
        if (closed.get()) throw StorageException.InvalidHandle(handle, "Input stream is closed")
    }
}

internal class MediaStoreOutputStream(
    private val handle: FileHandle,
    private val delegate: OutputStream,
    private val onPublish: (suspend () -> Unit)? = null,
    private val onCleanup: (suspend () -> Unit)? = null,
) : StorageOutputStream {
    private val closed = AtomicBoolean(false)
    private val closeMutex = Mutex()

    @Volatile
    private var closeFailure: Throwable? = null

    @Volatile
    private var failure: Throwable? = null

    override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
        requireRegion(buffer, offset, length)
        ensureOpen()
        try {
            withMediaStoreErrors(handle, ProviderOperation.WRITE) {
                withContext(Dispatchers.IO) {
                    currentCoroutineContext().ensureActive()
                    delegate.write(buffer, offset, length)
                    currentCoroutineContext().ensureActive()
                }
            }
        } catch (error: Throwable) {
            recordFailure(error)
            throw error
        }
    }

    override suspend fun flush() {
        ensureOpen()
        try {
            withMediaStoreErrors(handle, ProviderOperation.WRITE) {
                withContext(Dispatchers.IO) {
                    currentCoroutineContext().ensureActive()
                    delegate.flush()
                    currentCoroutineContext().ensureActive()
                }
            }
        } catch (error: Throwable) {
            recordFailure(error)
            throw error
        }
    }

    override suspend fun close() {
        val cancellation = currentCancellation()
        withContext(Dispatchers.IO + NonCancellable) {
            closeMutex.withLock {
                if (closed.get()) {
                    closeFailure?.let { throw it }
                    return@withLock
                }
                closed.set(true)
                val failures = mutableListOf<Throwable>()
                failure?.let { failures += it }
                cancellation?.let { failures += it }
                try {
                    delegate.flush()
                } catch (error: Throwable) {
                    failures += error
                }
                try {
                    delegate.close()
                } catch (error: Throwable) {
                    failures += error
                }

                if (failures.isEmpty() && onPublish != null) {
                    try {
                        onPublish()
                    } catch (error: Throwable) {
                        failures += error
                    }
                }
                if (failures.isNotEmpty() && onCleanup != null) {
                    try {
                        onCleanup()
                    } catch (error: Throwable) {
                        failures += error
                    }
                }

                val primary = failures.filterIsInstance<CancellationException>().firstOrNull()
                    ?: failures.firstOrNull()
                if (primary != null) {
                    failures.forEach { item ->
                        if (item !== primary) primary.addSuppressed(item)
                    }
                    val mapped = when (primary) {
                        is StorageException, is CancellationException -> primary
                        else -> mapMediaStoreError(primary, handle, ProviderOperation.WRITE)
                    }
                    closeFailure = mapped
                    throw mapped
                }
            }
        }
    }

    private fun recordFailure(error: Throwable) {
        val current = failure
        if (current == null) {
            failure = error
        } else if (current !== error) {
            current.addSuppressed(error)
        }
    }

    private fun ensureOpen() {
        if (closed.get()) throw StorageException.InvalidHandle(handle, "Output stream is closed")
    }

    private suspend fun currentCancellation(): CancellationException? = try {
        currentCoroutineContext().ensureActive()
        null
    } catch (error: CancellationException) {
        error
    }
}

private fun requireRegion(buffer: ByteArray, offset: Int, length: Int) {
    require(offset >= 0 && length >= 0 && offset <= buffer.size - length) { "Invalid buffer region" }
}
