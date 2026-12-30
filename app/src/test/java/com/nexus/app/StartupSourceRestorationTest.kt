package com.nexus.app

import com.nexus.core.models.StorageSourceDescriptor
import com.nexus.core.models.StorageSourceKind
import com.nexus.core.storageapi.StorageException
import com.nexus.core.storageapi.StorageSourceRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class StartupSourceRestorationTest {
    @Test
    fun repeatedCallsAreSerializedAndIdempotent() {
        runBlocking {
            var active = 0
            var maxActive = 0
            val repository = FakeRepository {
                active++
                maxActive = maxOf(maxActive, active)
                try {
                    delay(25)
                    listOf(descriptor())
                } finally {
                    active--
                }
            }
            val startup = StartupSourceRestoration(repository)

            val results = awaitAll(
                async { startup.restore() },
                async { startup.restore() },
            )

            assertEquals(2, repository.restoreCalls)
            assertEquals(1, maxActive)
            assertEquals(1, results[0].size)
            assertEquals(1, results[1].size)
            assertEquals(0, repository.otherCalls)
        }
    }

    @Test
    fun databaseFailureCanBeRetried() {
        runBlocking {
            val failure = StorageException.UnknownFailure(null, IOException("database unavailable"))
            var shouldFail = true
            val repository = FakeRepository {
                if (shouldFail) {
                    shouldFail = false
                    throw failure
                }
                emptyList()
            }
            val startup = StartupSourceRestoration(repository)

            val thrown = assertThrows(StorageException.UnknownFailure::class.java) {
                runBlocking { startup.restore() }
            }
            assertSame(failure, thrown)
            startup.restore()

            assertEquals(2, repository.restoreCalls)
        }
    }

    @Test
    fun cancellationIsPreservedAndCanBeRetried() {
        runBlocking {
            val cancellation = CancellationException("stop")
            var failure: Throwable? = cancellation
            val repository = FakeRepository {
                failure?.let { throw it }
                emptyList()
            }
            val startup = StartupSourceRestoration(repository)

            val thrown = assertThrows(CancellationException::class.java) {
                runBlocking { startup.restore() }
            }
            assertSame(cancellation, thrown)

            failure = null
            startup.restore()
            assertEquals(2, repository.restoreCalls)
        }
    }

    private fun descriptor() = StorageSourceDescriptor(
        sourceId = "source",
        providerId = "media-store",
        kind = StorageSourceKind.COLLECTION,
        category = "IMAGES",
    )

    private class FakeRepository(
        private val restoreBlock: suspend () -> List<StorageSourceDescriptor>,
    ) : StorageSourceRepository {
        var restoreCalls = 0
        var otherCalls = 0

        override suspend fun register(descriptor: StorageSourceDescriptor): StorageSourceDescriptor {
            otherCalls++
            throw UnsupportedOperationException()
        }

        override suspend fun restore(): List<StorageSourceDescriptor> {
            restoreCalls++
            return restoreBlock()
        }

        override suspend fun sources(providerId: String?): List<StorageSourceDescriptor> {
            otherCalls++
            return emptyList()
        }

        override suspend fun refreshAccess(
            providerId: String,
            sourceId: String,
        ): StorageSourceDescriptor {
            otherCalls++
            throw UnsupportedOperationException()
        }

        override suspend fun setEnabled(
            providerId: String,
            sourceId: String,
            enabled: Boolean,
        ): StorageSourceDescriptor {
            otherCalls++
            throw UnsupportedOperationException()
        }

        override suspend fun remove(providerId: String, sourceId: String) {
            otherCalls++
            throw UnsupportedOperationException()
        }
    }
}
