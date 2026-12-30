package com.nexus.storage.saf

import com.nexus.core.models.FileHandle
import com.nexus.core.storageapi.ProviderOperation
import com.nexus.core.storageapi.StorageException
import com.nexus.core.storageapi.StorageInputStream
import com.nexus.core.storageapi.StorageOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

internal class SafStorageInputStream(
    private val handle: FileHandle,
    private val delegate: InputStream,
) : StorageInputStream {
    private val closed = AtomicBoolean(false)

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

    override fun close() {
        if (closed.getAndSet(true)) return
        try {
            delegate.close()
        } catch (error: Throwable) {
            throw mapSafError(error, handle, ProviderOperation.READ)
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
                delegate.flush()
                currentCoroutineContext().ensureActive()
            }
        }
    }

    override fun close() {
        if (closed.getAndSet(true)) return
        var failure: Throwable? = null
        try {
            delegate.flush()
        } catch (error: Throwable) {
            failure = error
        }
        try {
            delegate.close()
        } catch (error: Throwable) {
            if (failure == null) failure = error else failure.addSuppressed(error)
        }
        if (failure != null) throw mapSafError(failure, handle, ProviderOperation.WRITE)
    }

    private fun ensureOpen() {
        if (closed.get()) throw StorageException.InvalidHandle(handle, "Output stream is closed")
    }
}

private fun requireRegion(buffer: ByteArray, offset: Int, length: Int) {
    require(offset >= 0 && length >= 0 && offset <= buffer.size - length) { "Invalid buffer region" }
}
