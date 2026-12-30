package com.nexus.storage.saf

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SafResourcesTest {
    @Test
    fun acquiredResourceIsReturnedWithoutBeingClosed() {
        runBlocking {
            val resource = TrackingCloseable()

            val opened = openSafResource { resource }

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
                openSafResource {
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

    private class TrackingCloseable : Closeable {
        var closeCount = 0
            private set

        override fun close() {
            closeCount++
        }
    }
}
