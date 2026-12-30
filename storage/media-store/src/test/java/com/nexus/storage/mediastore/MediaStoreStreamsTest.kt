package com.nexus.storage.mediastore

import com.nexus.core.models.FileHandle
import com.nexus.core.models.StorageUri
import com.nexus.core.storageapi.StorageException
import com.nexus.core.storageapi.use
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class MediaStoreStreamsTest {
    private val handle = FileHandle(
        sourceId = "source",
        uri = StorageUri("content://media/external/images/media/1"),
        providerId = MEDIA_STORE_PROVIDER_ID,
        documentId = "1",
        isDirectory = false,
    )

    @Test
    fun inputCloseRunsOffCallerThreadAndIsIdempotent() {
        val caller = Thread.currentThread()
        val delegate = TrackingInputStream()
        val stream = MediaStoreInputStream(handle, delegate)

        runBlocking {
            stream.close()
            stream.close()
        }

        assertEquals(1, delegate.closeCount)
        assertNotSame(caller, delegate.closeThread)
    }

    @Test
    fun outputCloseFailureIsRetainedWithoutDoubleClose() {
        val flushFailure = IOException("flush")
        val closeFailure = IOException("close")
        val delegate = TrackingOutputStream(flushFailure, closeFailure)
        val stream = MediaStoreOutputStream(handle, delegate)

        val first = assertThrows(StorageException.WriteFailure::class.java) {
            runBlocking { stream.close() }
        }
        val second = assertThrows(StorageException.WriteFailure::class.java) {
            runBlocking { stream.close() }
        }

        assertSame(first, second)
        assertSame(flushFailure, first.cause)
        assertEquals(listOf(closeFailure), first.cause?.suppressed?.toList())
        assertEquals(1, delegate.closeCount)
    }

    @Test
    fun cancellationCleansPendingWriteWithoutPublishing() {
        val delegate = ByteArrayOutputStream()
        var published = false
        var cleaned = false
        val stream = MediaStoreOutputStream(
            handle,
            delegate,
            onPublish = { published = true },
            onCleanup = { cleaned = true },
        )

        val started = CountDownLatch(1)
        runBlocking {
            val job = launch {
                stream.use {
                    started.countDown()
                    kotlinx.coroutines.delay(1_000)
                }
            }
            withContext(Dispatchers.IO) {
                assertTrue(started.await(5, TimeUnit.SECONDS))
            }
            job.cancel()
            withTimeout(5_000) { job.join() }
        }

        assertTrue(cleaned)
        assertFalse(published)
    }

    private class TrackingInputStream : ByteArrayInputStream(ByteArray(0)) {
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

    private class TrackingOutputStream(
        private val flushFailure: IOException,
        private val closeFailure: IOException,
    ) : ByteArrayOutputStream() {
        var closeCount = 0
            private set

        override fun flush() {
            throw flushFailure
        }

        override fun close() {
            closeCount++
            throw closeFailure
        }
    }
}
