package com.nexus.storage.saf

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

internal class SafStorageInputStream(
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
        return withSafErrors(handle, ProviderOperation.READ) {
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
                    val failure = mapSafError(error, handle, ProviderOperation.READ)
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

internal class SafStorageOutputStream(
    private val handle: FileHandle,
    private val delegate: OutputStream,
) : StorageOutputStream {
    private val closed = AtomicBoolean(false)
    private val closeMutex = Mutex()

    @Volatile
    private var closeFailure: Throwable? = null

    override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
        requireRegion(buffer, offset, length)
        ensureOpen()
        withSafErrors(handle, ProviderOperation.WRITE) {
            withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                delegate.write(buffer, offset, length)
                currentCoroutineContext().ensureActive()
            }
        }
    }

    override suspend fun flush() {
        ensureOpen()
        withSafErrors(handle, ProviderOperation.WRITE) {
            withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                delegate.flush()
                currentCoroutineContext().ensureActive()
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
                val failures = mutableListOf<Throwable>()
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

                val primary = failures.filterIsInstance<CancellationException>().firstOrNull()
                    ?: failures.firstOrNull()
                if (primary != null) {
                    failures.forEach { failure ->
                        if (failure !== primary) primary.addSuppressed(failure)
                    }
                    val mapped = if (primary is CancellationException) {
                        primary
                    } else {
                        mapSafError(primary, handle, ProviderOperation.WRITE)
                    }
                    closeFailure = mapped
                    throw mapped
                }
            }
        }
    }

    private fun ensureOpen() {
        if (closed.get()) throw StorageException.InvalidHandle(handle, "Output stream is closed")
    }
}

private fun requireRegion(buffer: ByteArray, offset: Int, length: Int) {
    require(offset >= 0 && length >= 0 && offset <= buffer.size - length) { "Invalid buffer region" }
}
