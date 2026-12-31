package com.nexus.storage.saf

import com.nexus.core.models.FileHandle
import com.nexus.core.models.StorageUri
import com.nexus.core.storageapi.StorageException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SafStreamsTest {
    private val handle = FileHandle(
        sourceId = "source",
        uri = StorageUri("content://documents/document/file"),
        providerId = "saf",
        documentId = "file",
        isDirectory = false,
    )

    @Test
    fun inputCloseRunsOffCallerThreadAndIsIdempotent() {
        val caller = Thread.currentThread()
        val delegate = TrackingInputStream()
        val stream = SafStorageInputStream(handle, delegate)

        runBlocking {
            stream.close()
            stream.close()
        }

        assertEquals(1, delegate.closeCount)
        assertNotSame(caller, delegate.closeThread)
    }

    @Test
    fun outputFlushAndCloseRunOffCallerThread() {
        val caller = Thread.currentThread()
        val delegate = TrackingOutputStream()
        val stream = SafStorageOutputStream(handle, delegate)

        runBlocking {
            stream.flush()
            stream.close()
        }

        assertEquals(2, delegate.flushCount)
        assertEquals(1, delegate.closeCount)
        assertNotSame(caller, delegate.flushThread)
        assertNotSame(caller, delegate.closeThread)
    }

    @Test
    fun closeFailureIsRetainedAndDoesNotDoubleClose() {
        val flushFailure = IOException("flush failed")
        val closeFailure = IOException("close failed")
        val delegate = TrackingOutputStream(flushFailure, closeFailure)
        val stream = SafStorageOutputStream(handle, delegate)

        val first = assertThrows(StorageException.WriteFailure::class.java) {
            runBlocking { stream.close() }
        }
        val second = assertThrows(StorageException.WriteFailure::class.java) {
            runBlocking { stream.close() }
        }

        assertSame(first, second)
        assertSame(flushFailure, first.cause)
        assertEquals(listOf(closeFailure), first.cause?.suppressed?.toList())
        assertEquals(1, delegate.flushCount)
        assertEquals(1, delegate.closeCount)
    }

    @Test
    fun cancellationDoesNotPreventEssentialClose() {
        val delegate = SlowCloseInputStream()
        val stream = SafStorageInputStream(handle, delegate)

        runBlocking {
            val job = launch { stream.close() }
            withContext(Dispatchers.IO) {
                assertTrue(delegate.started.await(5, TimeUnit.SECONDS))
            }
            job.cancel()
            withTimeout(5_000) { job.join() }
        }

        assertTrue(delegate.closed)
        assertEquals(1, delegate.closeCount)
    }

    private open class TrackingInputStream : ByteArrayInputStream(ByteArray(0)) {
        var closeCount = 0
            private set
        var closeThread: Thread? = null
            private set

        override fun close() {
            closeCount++
            closeThread = Thread.currentThread()
            super.close()
        }
    }

    private class SlowCloseInputStream : TrackingInputStream() {
        val started = CountDownLatch(1)

        @Volatile
        var closed = false
            private set

        override fun close() {
            started.countDown()
            try {
                Thread.sleep(100)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            closed = true
            super.close()
        }
    }

    private class TrackingOutputStream(
        private val flushFailure: IOException? = null,
        private val closeFailure: IOException? = null,
    ) : ByteArrayOutputStream() {
        var flushCount = 0
            private set
        var closeCount = 0
            private set
        var flushThread: Thread? = null
            private set
        var closeThread: Thread? = null
            private set

        override fun flush() {
            flushCount++
            flushThread = Thread.currentThread()
            flushFailure?.let { throw it }
            super.flush()
        }

        override fun close() {
            closeCount++
            closeThread = Thread.currentThread()
            closeFailure?.let { throw it }
            super.close()
        }
    }
}
