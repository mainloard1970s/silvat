package com.nexus.core.storageapi

import java.io.Closeable

/**
 * Caller-owned streaming input. Implementations must perform blocking provider I/O away from
 * the caller's thread. [read] returns -1 at end of stream and never returns the whole file.
 * Close is idempotent; callers must close every stream, normally with `use`.
 */
interface StorageInputStream : Closeable {
    suspend fun read(
        buffer: ByteArray,
        offset: Int = 0,
        length: Int = buffer.size - offset,
    ): Int

    override fun close()
}

/**
 * Caller-owned streaming output. [close] flushes and releases resources but is not an atomic
 * commit guarantee. A failed, cancelled, or abandoned write may leave partial content; callers
 * must re-query metadata instead of assuming rollback. Implementations must not block the
 * caller's thread and must propagate coroutine cancellation.
 */
interface StorageOutputStream : Closeable {
    suspend fun write(
        buffer: ByteArray,
        offset: Int = 0,
        length: Int = buffer.size - offset,
    )

    suspend fun flush()

    override fun close()
}
