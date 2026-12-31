package com.nexus.core.storageapi

import com.nexus.core.models.CapabilityState
import com.nexus.core.models.FileCapabilities
import com.nexus.core.models.FileHandle
import com.nexus.core.models.FileMetadata
import com.nexus.core.models.StorageUri
import com.nexus.core.storageapi.fake.InMemoryStorageProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CancellationException

class InMemoryStorageProviderTest {
    private fun newProvider() = InMemoryStorageProvider(clock = { 1_000L })

    private fun createFile(provider: InMemoryStorageProvider, name: String = "file.txt"): FileHandle =
        runBlocking { provider.createFile(provider.rootHandle, name, "text/plain") }

    private suspend fun write(provider: InMemoryStorageProvider, handle: FileHandle, content: ByteArray) {
        provider.openWrite(handle).use { output ->
            output.write(content)
            output.flush()
        }
    }

    private suspend fun read(
        provider: InMemoryStorageProvider,
        handle: FileHandle,
        chunkSize: Int = 4,
    ): ByteArray {
        val result = ByteArrayOutputStream()
        provider.openRead(handle).use { input ->
            val buffer = ByteArray(chunkSize)
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                result.write(buffer, 0, count)
            }
        }
        return result.toByteArray()
    }

    @Test
    fun identityIsStableAcrossMetadataQueries() {
        val provider = newProvider()
        val handle = createFile(provider)

        val metadata = runBlocking { provider.queryMetadata(handle) }

        assertEquals(handle, metadata.handle)
        assertEquals(handle.identityKey, metadata.handle.identityKey)
        assertEquals("fake", metadata.providerId)
    }

    @Test
    fun unknownMetadataRemainsUnknown() {
        val provider = newProvider()
        val handle = createFile(provider)

        runBlocking {
            provider.updateMetadata(handle) {
                it.copy(
                    displayName = null,
                    mimeType = null,
                    sizeBytes = null,
                    lastModifiedEpochMillis = null,
                    createdEpochMillis = null,
                    capabilities = FileCapabilities(),
                )
            }
            val metadata = provider.queryMetadata(handle)

            assertNull(metadata.displayName)
            assertNull(metadata.mimeType)
            assertNull(metadata.sizeBytes)
            assertNull(metadata.lastModifiedEpochMillis)
            assertNull(metadata.createdEpochMillis)
            assertEquals(CapabilityState.UNKNOWN, metadata.capabilities.read)
        }
    }

    @Test
    fun readWriteStreamingRoundTripsContentInChunks() {
        val provider = newProvider()
        val handle = createFile(provider)
        val content = "NEXUS streaming content".toByteArray()

        runBlocking {
            write(provider, handle, content)
            assertArrayEquals(content, read(provider, handle, chunkSize = 3))
            assertEquals(content.size.toLong(), provider.queryMetadata(handle).sizeBytes)
        }
    }

    @Test
    fun appendModePreservesExistingContent() {
        val provider = newProvider()
        val handle = createFile(provider)

        runBlocking {
            write(provider, handle, "base".toByteArray())
            provider.openWrite(handle, WriteMode.APPEND).use { output ->
                output.write("-appended".toByteArray())
            }
            assertArrayEquals("base-appended".toByteArray(), read(provider, handle))
        }
    }

    @Test
    fun directoryListingSupportsPaginationAndResume() {
        val provider = newProvider()

        runBlocking {
            provider.createFile(provider.rootHandle, "a.txt")
            provider.createFile(provider.rootHandle, "b.txt")
            provider.createFile(provider.rootHandle, "c.txt")

            val pages = provider.listDirectory(provider.rootHandle, pageSize = 2).toList()

            assertEquals(2, pages.size)
            assertEquals(listOf("a.txt", "b.txt"), pages[0].items.map { it.displayName })
            assertEquals("2", pages[0].nextPageToken)
            assertEquals(listOf("c.txt"), pages[1].items.map { it.displayName })
            assertNull(pages[1].nextPageToken)

            val resumed = provider.listDirectory(
                provider.rootHandle,
                pageSize = 2,
                pageToken = pages[0].nextPageToken,
            ).toList()
            assertEquals(listOf("c.txt"), resumed.single().items.map { it.displayName })
        }
    }

    @Test
    fun emptyDirectoryEmitsAnEmptyPage() {
        val provider = newProvider()
        val directory = runBlocking { provider.createDirectory(provider.rootHandle, "empty") }

        val pages = runBlocking { provider.listDirectory(directory).toList() }

        assertEquals(1, pages.size)
        assertTrue(pages.single().items.isEmpty())
        assertNull(pages.single().nextPageToken)
    }

    @Test
    fun unsupportedProviderOperationIsTyped() {
        val provider = newProvider()
        val handle = createFile(provider)
        provider.supportedOperations = provider.supportedOperations - ProviderOperation.WRITE

        val error = assertThrows(StorageException.UnsupportedOperation::class.java) {
            runBlocking { provider.openWrite(handle) }
        }

        assertEquals(ProviderOperation.WRITE, error.operation)
    }

    @Test
    fun defaultOptionalOperationsDoNotRequireImplementation() {
        val delegate = newProvider()
        val handle = createFile(delegate)
        val provider = ReadOnlyProvider(delegate)

        val error = assertThrows(StorageException.UnsupportedOperation::class.java) {
            runBlocking { provider.delete(handle) }
        }

        assertEquals(ProviderOperation.DELETE, error.operation)
    }

    @Test
    fun permissionDenialAndRevocationAreDistinct() {
        val provider = newProvider()
        val handle = createFile(provider)
        val requirement = AccessRequirement.ReauthorizeUri(handle.uri)

        provider.denyPermission(handle, requirement)
        val denied = assertThrows(StorageException.PermissionDenied::class.java) {
            runBlocking { provider.queryMetadata(handle) }
        }
        assertEquals(requirement, denied.requirement)

        provider.clearAccessFailures(handle)
        provider.revokePermission(handle, requirement)
        val revoked = assertThrows(StorageException.PermissionRevoked::class.java) {
            runBlocking { provider.openRead(handle) }
        }
        assertEquals(requirement, revoked.requirement)
    }

    @Test
    fun missingAndInvalidHandlesAreMapped() {
        val provider = newProvider()
        val missing = FileHandle(
            sourceId = "memory",
            uri = StorageUri("fake://memory/missing"),
            providerId = "fake",
            documentId = "missing",
            volumeId = "volume-1",
            isDirectory = false,
        )

        assertThrows(StorageException.NotFound::class.java) {
            runBlocking { provider.queryMetadata(missing) }
        }
        assertThrows(StorageException.InvalidHandle::class.java) {
            runBlocking { provider.queryMetadata(missing.copy(providerId = "other")) }
        }
    }

    @Test
    fun writeFailurePreservesCauseAndDoesNotCommit() {
        val provider = newProvider()
        val handle = createFile(provider)
        val original = "original".toByteArray()
        runBlocking { write(provider, handle, original) }
        val cause = IOException("simulated disk failure")
        provider.failWrites(handle, cause)

        val error = assertThrows(StorageException.WriteFailure::class.java) {
            runBlocking {
                provider.openWrite(handle).use { output ->
                    output.write("replacement".toByteArray())
                }
            }
        }

        assertSame(cause, error.cause)
        assertArrayEquals(original, provider.contentOf(handle))
    }

    @Test
    fun unsupportedAndTemporarilyUnavailableCapabilitiesAreDistinct() {
        val provider = newProvider()
        val handle = createFile(provider)

        runBlocking {
            provider.updateMetadata(handle) {
                it.copy(capabilities = FileCapabilities(write = CapabilityState.UNSUPPORTED))
            }
        }
        val unsupported = assertThrows(StorageException.UnsupportedOperation::class.java) {
            runBlocking { provider.openWrite(handle) }
        }
        assertEquals(ProviderOperation.WRITE, unsupported.operation)

        runBlocking {
            provider.updateMetadata(handle) {
                it.copy(capabilities = FileCapabilities(write = CapabilityState.TEMPORARILY_UNAVAILABLE))
            }
        }
        assertThrows(StorageException.ProviderUnavailable::class.java) {
            runBlocking { provider.openWrite(handle) }
        }
    }

    @Test
    fun cancellationDuringOpenIsPropagated() {
        val provider = newProvider()
        val handle = createFile(provider)
        provider.openReadDelayMillis = 60_000

        assertThrows(CancellationException::class.java) {
            runBlocking {
                withTimeout(100) { provider.openRead(handle) }
            }
        }
    }

    @Test
    fun renameAndDeleteWorkWhenSupported() {
        val provider = newProvider()
        val handle = createFile(provider, "old.txt")

        runBlocking {
            val renamed = provider.rename(handle, "new.txt")
            assertEquals(handle, renamed)
            assertEquals("new.txt", provider.queryMetadata(handle).displayName)
            provider.delete(handle)
        }

        assertThrows(StorageException.NotFound::class.java) {
            runBlocking { provider.queryMetadata(handle) }
        }
    }

    @Test
    fun duplicateNamesAreRejected() {
        val provider = newProvider()
        createFile(provider, "duplicate.txt")

        assertThrows(StorageException.AlreadyExists::class.java) {
            runBlocking { provider.createFile(provider.rootHandle, "duplicate.txt") }
        }
    }

    @Test
    fun providerUnavailableIsReported() {
        val provider = newProvider()
        val handle = createFile(provider)
        provider.setUnavailable(true)

        assertThrows(StorageException.ProviderUnavailable::class.java) {
            runBlocking { provider.queryMetadata(handle) }
        }
    }

    private class ReadOnlyProvider(
        private val delegate: InMemoryStorageProvider,
    ) : StorageProvider {
        override val providerId: String
            get() = delegate.providerId

        override val supportedOperations: Set<ProviderOperation> = setOf(
            ProviderOperation.QUERY_METADATA,
            ProviderOperation.LIST_DIRECTORY,
            ProviderOperation.READ,
            ProviderOperation.CHECK_ACCESSIBILITY,
        )

        override suspend fun queryMetadata(handle: FileHandle): FileMetadata =
            delegate.queryMetadata(handle)

        override fun listDirectory(
            directory: FileHandle,
            pageSize: Int,
            pageToken: String?,
        ): Flow<DirectoryPage> = delegate.listDirectory(directory, pageSize, pageToken)

        override suspend fun openRead(handle: FileHandle): StorageInputStream =
            delegate.openRead(handle)
    }
}
