package com.nexus.storage.mediastore

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MediaStoreResourcesTest {
    @Test
    fun acquiredResourceIsReturnedWithoutBeingClosed() {
        runBlocking {
            val resource = TrackingCloseable()
            val opened = openMediaStoreResource { resource }
            assertSame(resource, opened)
            assertEquals(0, resource.closeCount)
        }
    }

    @Test
    fun cancellationDuringAcquisitionClosesResource() {
        val resource = TrackingCloseable()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)

        runBlocking {
            val deferred = async {
                openMediaStoreResource {
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    resource
                }
            }
            withContext(Dispatchers.IO) {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
            }
            deferred.cancel()
            withContext(Dispatchers.IO) { release.countDown() }
            withTimeout(5_000) { deferred.join() }
            assertTrue(deferred.isCancelled)
        }

        assertEquals(1, resource.closeCount)
    }

    @Test
    fun closeFailureIsSuppressedOntoPrimaryFailure() {
        val primary = IOException("primary")
        val closeFailure = IOException("close")
        val resource = TrackingCloseable(closeFailure)

        val thrown = assertThrows(IOException::class.java) {
            runBlocking {
                try {
                    throw primary
                } finally {
                    closeMediaStoreResource(resource, primary)
                }
            }
        }

        assertSame(primary, thrown)
        assertEquals(1, primary.suppressed.size)
        assertTrue(primary.suppressed[0] is IOException)
        assertEquals(closeFailure.message, primary.suppressed[0].message)
    }

    private class TrackingCloseable(
        private val closeFailure: IOException? = null,
    ) : Closeable {
        var closeCount = 0
            private set

        override fun close() {
            closeCount++
            closeFailure?.let { throw it }
        }
    }
}
