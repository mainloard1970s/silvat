package com.nexus.data.repositories

import com.nexus.core.models.StorageSourceAccessState
import com.nexus.core.models.StorageSourceDescriptor
import com.nexus.core.models.StorageSourceKind
import com.nexus.core.storageapi.StorageException
import com.nexus.core.storageapi.StorageSourceDescriptorStore
import com.nexus.core.storageapi.StorageSourceRestorer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class DurableStorageSourceRepositoryTest {
    @Test
    fun registrationAndRestoreAreIdempotentAcrossRecreation() = runBlocking {
        val store = FakeStore()
        val restorer = FakeRestorer("media-store")
        val repository = repository(store, restorer)
        val descriptor = descriptor()

        repository.register(descriptor)
        repository.register(descriptor)
        assertEquals(1, store.findAll().size)

        val recreatedRestorer = FakeRestorer("media-store")
        val recreated = repository(store, recreatedRestorer)
        val restored = recreated.restore()

        assertEquals(1, restored.size)
        assertEquals("source", restored.single().sourceId)
        assertEquals(setOf("source"), recreatedRestorer.registered)
        assertEquals(1, store.findAll().size)
    }

    @Test
    fun revokedAccessIsPersistedWithoutDeletingSource() = runBlocking {
        val store = FakeStore()
        val restorer = FakeRestorer("media-store")
        val repository = repository(store, restorer)
        repository.register(descriptor())
        restorer.restoreState = StorageSourceAccessState.PERMISSION_REVOKED

        val restored = repository.restore().single()

        assertEquals(StorageSourceAccessState.PERMISSION_REVOKED, restored.lastAccessState)
        assertTrue(restored.enabled)
        assertEquals(1, store.findAll().size)
    }

    @Test
    fun unavailableVolumeRemainsRegisteredButUnavailable() = runBlocking {
        val store = FakeStore()
        val restorer = FakeRestorer("media-store")
        val repository = repository(store, restorer)
        repository.register(descriptor())
        restorer.restoreState = StorageSourceAccessState.TEMPORARILY_UNAVAILABLE

        val restored = repository.restore().single()

        assertEquals(StorageSourceAccessState.TEMPORARILY_UNAVAILABLE, restored.lastAccessState)
        assertTrue(restored.enabled)
        assertEquals("external_primary", restored.volumeId)
    }

    @Test
    fun disableDoesNotReleaseGrantAndReenableRestoresSource() = runBlocking {
        val store = FakeStore()
        val restorer = FakeRestorer("saf")
        val repository = repository(store, restorer)
        repository.register(descriptor(providerId = "saf", kind = StorageSourceKind.TREE))

        val disabled = repository.setEnabled("saf", "source", false)

        assertFalse(disabled.enabled)
        assertEquals(1, restorer.unregisterCount)
        assertEquals(0, restorer.releaseCount)

        val recreatedRestorer = FakeRestorer("saf")
        val recreated = repository(store, recreatedRestorer)
        recreated.restore()
        assertTrue(recreatedRestorer.registered.isEmpty())

        val enabled = recreated.setEnabled("saf", "source", true)
        assertTrue(enabled.enabled)
        assertEquals(setOf("source"), recreatedRestorer.registered)
        assertEquals(0, recreatedRestorer.releaseCount)
    }

    @Test
    fun failedRemovalRemainsPendingAndCannotBeResurrected() = runBlocking {
        val store = FakeStore()
        val restorer = FakeRestorer("media-store")
        val repository = repository(store, restorer)
        repository.register(descriptor())
        restorer.failRemove = true

        assertThrows(StorageException.WriteFailure::class.java) {
            runBlocking { repository.remove("media-store", "source") }
        }
        val pending = store.find("media-store", "source")!!
        assertTrue(pending.removalPending)
        assertFalse(pending.enabled)

        restorer.failRemove = false
        repository.restore()
        assertTrue(store.find("media-store", "source")!!.removalPending)
        assertFalse(restorer.registered.contains("source"))

        repository.remove("media-store", "source")
        assertNull(store.find("media-store", "source"))
    }

    @Test
    fun removalCanRetryAfterProviderCleanupBeforeDatabaseDelete() = runBlocking {
        val store = FakeStore()
        val restorer = FakeRestorer("media-store")
        val repository = repository(store, restorer)
        repository.register(descriptor())
        store.deleteFailuresRemaining = 1

        assertThrows(StorageException.UnknownFailure::class.java) {
            runBlocking { repository.remove("media-store", "source") }
        }
        assertTrue(store.find("media-store", "source")!!.removalPending)

        val recreatedRestorer = FakeRestorer("media-store")
        val recreated = repository(store, recreatedRestorer)
        recreated.restore()
        assertTrue(store.find("media-store", "source")!!.removalPending)

        recreated.remove("media-store", "source")
        assertNull(store.find("media-store", "source"))
    }

    @Test
    fun documentIdentityIsNotElevatedDuringDiscovery() = runBlocking {
        val store = FakeStore()
        val restorer = FakeRestorer("saf")
        restorer.discovered += descriptor(
            sourceId = "document",
            providerId = "saf",
            kind = StorageSourceKind.DOCUMENT,
            category = "documents",
            volumeId = null,
        )
        val repository = repository(store, restorer)

        val restored = repository.restore().single()

        assertEquals(StorageSourceKind.DOCUMENT, restored.kind)
        assertTrue(restored.enabled)
    }

    @Test
    fun changedIdentityIsRejectedInsteadOfReplaced() = runBlocking {
        val store = FakeStore()
        val repository = repository(store, FakeRestorer("media-store"))
        repository.register(descriptor())

        assertThrows(StorageException.InvalidHandle::class.java) {
            runBlocking { repository.register(descriptor(category = "VIDEO")) }
        }

        assertEquals("IMAGES", store.find("media-store", "source")?.category)
    }

    @Test
    fun cancellationIsNotWrappedOrHidden() = runBlocking {
        val store = FakeStore()
        val restorer = FakeRestorer("media-store")
        val repository = repository(store, restorer)
        repository.register(descriptor())
        val cancellation = CancellationException("stop")
        restorer.refreshFailure = cancellation

        val thrown = assertThrows(CancellationException::class.java) {
            runBlocking { repository.refreshAccess("media-store", "source") }
        }

        assertSame(cancellation, thrown)
        assertEquals(
            StorageSourceAccessState.ACCESSIBLE,
            store.find("media-store", "source")?.lastAccessState,
        )
    }

    private fun repository(
        store: StorageSourceDescriptorStore,
        restorer: StorageSourceRestorer,
    ) = DurableStorageSourceRepository(store, listOf(restorer), { 1_000L })

    private fun descriptor(
        sourceId: String = "source",
        providerId: String = "media-store",
        kind: StorageSourceKind = StorageSourceKind.COLLECTION,
        category: String = "IMAGES",
        volumeId: String? = if (providerId == "media-store") "external_primary" else null,
    ) = StorageSourceDescriptor(
        sourceId = sourceId,
        providerId = providerId,
        kind = kind,
        category = category,
        volumeId = volumeId,
        displayName = "Source",
        registeredAtEpochMillis = 100L,
        lastSuccessfulAccessCheckEpochMillis = 101L,
        lastAccessState = StorageSourceAccessState.ACCESSIBLE,
    )

    private class FakeStore : StorageSourceDescriptorStore {
        private val values = linkedMapOf<Pair<String, String>, StorageSourceDescriptor>()
        var deleteFailuresRemaining = 0

        override suspend fun find(providerId: String, sourceId: String): StorageSourceDescriptor? =
            values[providerId to sourceId]

        override suspend fun findAll(providerId: String?): List<StorageSourceDescriptor> =
            values.values.filter { providerId == null || it.providerId == providerId }

        override suspend fun upsert(descriptor: StorageSourceDescriptor) {
            values[descriptor.providerId to descriptor.sourceId] = descriptor
        }

        override suspend fun replaceAll(descriptors: List<StorageSourceDescriptor>) {
            values.clear()
            descriptors.forEach { values[it.providerId to it.sourceId] = it }
        }

        override suspend fun delete(providerId: String, sourceId: String): Boolean {
            if (deleteFailuresRemaining > 0) {
                deleteFailuresRemaining--
                throw StorageException.UnknownFailure(null, IOException("delete failed"))
            }
            return values.remove(providerId to sourceId) != null
        }
    }

    private class FakeRestorer(
        override val providerId: String,
    ) : StorageSourceRestorer {
        val registered = mutableSetOf<String>()
        val discovered = mutableListOf<StorageSourceDescriptor>()
        var restoreState = StorageSourceAccessState.ACCESSIBLE
        var refreshFailure: Throwable? = null
        var failRemove = false
        var unregisterCount = 0
        var releaseCount = 0

        override suspend fun register(descriptor: StorageSourceDescriptor): StorageSourceDescriptor {
            registered += descriptor.sourceId
            return descriptor.copy(lastAccessState = StorageSourceAccessState.ACCESSIBLE)
        }

        override suspend fun restore(
            descriptors: List<StorageSourceDescriptor>,
        ): List<StorageSourceDescriptor> {
            val restored = descriptors.map { descriptor ->
                if (descriptor.enabled && !descriptor.removalPending) {
                    registered += descriptor.sourceId
                } else {
                    registered -= descriptor.sourceId
                }
                descriptor.copy(lastAccessState = restoreState)
            }
            return restored + discovered
        }

        override suspend fun refreshAccess(
            descriptor: StorageSourceDescriptor,
        ): StorageSourceDescriptor {
            refreshFailure?.let { throw it }
            return descriptor.copy(lastAccessState = restoreState)
        }

        override suspend fun setEnabled(
            descriptor: StorageSourceDescriptor,
            enabled: Boolean,
        ): StorageSourceDescriptor {
            if (enabled) {
                registered += descriptor.sourceId
            } else {
                registered -= descriptor.sourceId
                unregisterCount++
            }
            return descriptor.copy(
                lastAccessState = if (enabled) {
                    StorageSourceAccessState.ACCESSIBLE
                } else {
                    StorageSourceAccessState.UNKNOWN
                },
            )
        }

        override suspend fun remove(descriptor: StorageSourceDescriptor) {
            if (failRemove) throw StorageException.WriteFailure(null, IOException("remove failed"))
            registered -= descriptor.sourceId
            releaseCount++
        }
    }
}
