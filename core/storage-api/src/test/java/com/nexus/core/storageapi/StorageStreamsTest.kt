package com.nexus.core.storageapi

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CancellationException

class StorageStreamsTest {
    @Test
    fun useClosesAfterSuccessAndFailure() {
        runBlocking {
            val successful = TestStream()
            assertEquals("result", successful.use { "result" })
            assertEquals(1, successful.closeCount)

            val primary = IOException("block failed")
            val failed = TestStream()
            val thrown = assertThrows(IOException::class.java) {
                runBlocking { failed.use { throw primary } }
            }
            assertSame(primary, thrown)
            assertEquals(1, failed.closeCount)
        }
    }

    @Test
    fun usePreservesPrimaryFailureAndSuppressesCloseFailure() {
        val primary = IOException("primary")
        val closeFailure = IOException("close")
        val stream = TestStream(closeFailure)

        val thrown = assertThrows(IOException::class.java) {
            runBlocking { stream.use { throw primary } }
        }

        assertSame(primary, thrown)
        assertEquals(listOf(closeFailure), thrown.suppressed.toList())
        assertEquals(1, stream.closeCount)
    }

    @Test
    fun useReportsCloseFailureWhenBlockSucceeds() {
        val closeFailure = IOException("close")
        val stream = TestStream(closeFailure)

        val thrown = assertThrows(IOException::class.java) {
            runBlocking {
                val result = stream.use { "result" }
                assertEquals("result", result)
            }
        }

        assertSame(closeFailure, thrown)
        assertEquals(1, stream.closeCount)
    }

    @Test
    fun useClosesWhenBlockIsCancelled() {
        val stream = TestStream()

        assertThrows(CancellationException::class.java) {
            runBlocking {
                withTimeout(50) {
                    stream.use { delay(1_000) }
                }
            }
        }

        assertEquals(1, stream.closeCount)
    }

    private class TestStream(
        private val closeFailure: Throwable? = null,
    ) : StorageStream {
        var closeCount = 0
            private set

        override suspend fun close() {
            closeCount++
            closeFailure?.let { throw it }
        }
    }
}
