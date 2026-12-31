package com.nexus.core.storageapi

/** Common contract for caller-owned storage streams. */
interface StorageStream {
    /** Releases the stream. Implementations must not perform blocking I/O on the caller's thread. */
    suspend fun close()
}

/**
 * Caller-owned streaming input. [read] returns -1 at end of stream and never returns the whole file.
 * Implementations must move blocking provider I/O off the caller's thread, including during close.
 * Close is idempotent; callers must close every stream, normally with the suspending [use] helper.
 */
interface StorageInputStream : StorageStream {
    suspend fun read(
        buffer: ByteArray,
        offset: Int = 0,
        length: Int = buffer.size - offset,
    ): Int
}

/**
 * Caller-owned streaming output. [close] flushes and releases resources but is not an atomic
 * commit guarantee. A failed, cancelled, or abandoned write may leave partial content; callers
 * must re-query metadata instead of assuming rollback. Implementations must not block the
 * caller's thread and must propagate coroutine cancellation.
 */
interface StorageOutputStream : StorageStream {
    suspend fun write(
        buffer: ByteArray,
        offset: Int = 0,
        length: Int = buffer.size - offset,
    )

    suspend fun flush()
}

/**
 * Closes a storage stream after [block], including when [block] is cancelled. If both the block
 * and close fail, the block failure is preserved and the close failure is suppressed.
 */
suspend fun <T : StorageStream, R> T.use(block: suspend (T) -> R): R {
    var failure: Throwable? = null
    try {
        return block(this)
    } catch (throwable: Throwable) {
        failure = throwable
        throw throwable
    } finally {
        try {
            close()
        } catch (closeFailure: Throwable) {
            val primary = failure
            if (primary == null) throw closeFailure
            if (primary !== closeFailure) primary.addSuppressed(closeFailure)
        }
    }
}
