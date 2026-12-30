package com.nexus.storage.saf

import com.nexus.core.models.FileHandle
import com.nexus.core.models.StorageUri
import com.nexus.core.storageapi.ProviderOperation
import com.nexus.core.storageapi.StorageException
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException

class SafErrorMapperTest {
    private val handle = FileHandle(
        sourceId = "source",
        uri = StorageUri("content://documents/document/file"),
        providerId = "saf",
        documentId = "file",
        isDirectory = false,
    )

    @Test
    fun androidAndIoFailuresMapToTypedErrorsWithCauses() {
        val security = SecurityException("denied")
        val denied = SafErrorMapper.map(security, handle, ProviderOperation.READ)
        assertTrue(denied is StorageException.PermissionDenied)
        assertSame(security, denied.cause)

        val missing = FileNotFoundException("missing")
        val notFound = SafErrorMapper.map(missing, handle, ProviderOperation.READ)
        assertTrue(notFound is StorageException.NotFound)
        assertSame(missing, notFound.cause)

        val io = IOException("broken")
        val write = SafErrorMapper.map(io, handle, ProviderOperation.WRITE)
        assertTrue(write is StorageException.WriteFailure)
        assertSame(io, write.cause)
        assertTrue(
            SafErrorMapper.map(io, handle, ProviderOperation.READ)
                is StorageException.ReadFailure,
        )
    }

    @Test
    fun tokenKeyFailuresAreProviderUnavailable() {
        val failure = SafResumeTokenKeyException(IOException("key unavailable"))

        val mapped = SafErrorMapper.map(failure, handle, ProviderOperation.LIST_DIRECTORY)

        assertTrue(mapped is StorageException.ProviderUnavailable)
        assertSame(failure, mapped.cause)
    }

    @Test
    fun invalidUriAndUnknownFailuresAreNotMisclassified() {
        val invalid = IllegalArgumentException("bad URI")
        val mapped = SafErrorMapper.map(invalid, handle, ProviderOperation.QUERY_METADATA)
        assertTrue(mapped is StorageException.InvalidHandle)
        assertSame(invalid, mapped.cause)

        val unknown = IllegalStateException("provider failure")
        assertTrue(
            SafErrorMapper.map(unknown, handle, ProviderOperation.READ)
                is StorageException.UnknownFailure,
        )
    }
}
