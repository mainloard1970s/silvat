package com.nexus.storage.mediastore

import com.nexus.core.models.FileHandle
import com.nexus.core.models.StorageUri
import com.nexus.core.storageapi.ProviderOperation
import com.nexus.core.storageapi.StorageException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.CancellationException

class MediaStoreErrorMapperTest {
    private val handle = FileHandle(
        sourceId = "source",
        uri = StorageUri("content://media/external/images/media/1"),
        providerId = MEDIA_STORE_PROVIDER_ID,
        documentId = "1",
        isDirectory = false,
    )

    @Test
    fun androidAndIoFailuresMapToTypedErrors() {
        val security = SecurityException("denied")
        val denied = MediaStoreErrorMapper.map(security, handle, ProviderOperation.READ)
        assertTrue(denied is StorageException.PermissionDenied)
        assertSame(security, denied.cause)

        val missing = FileNotFoundException("missing")
        assertTrue(
            MediaStoreErrorMapper.map(missing, handle, ProviderOperation.READ)
                is StorageException.NotFound,
        )
        assertTrue(
            MediaStoreErrorMapper.map(IOException("broken"), handle, ProviderOperation.WRITE)
                is StorageException.WriteFailure,
        )
        assertTrue(
            MediaStoreErrorMapper.map(IOException("broken"), handle, ProviderOperation.READ)
                is StorageException.ReadFailure,
        )
    }

    @Test
    fun tokenKeyFailuresAreProviderUnavailable() {
        val failure = MediaStoreResumeTokenKeyException(IOException("key unavailable"))
        val mapped = MediaStoreErrorMapper.map(failure, handle, ProviderOperation.LIST_DIRECTORY)
        assertTrue(mapped is StorageException.ProviderUnavailable)
        assertSame(failure, mapped.cause)
    }

    @Test
    fun cancellationIsNotWrapped() {
        val cancellation = CancellationException("stop")
        val thrown = assertThrows(CancellationException::class.java) {
            runBlocking {
                withMediaStoreErrors(handle, ProviderOperation.READ) { throw cancellation }
            }
        }
        assertSame(cancellation, thrown)
    }
}
