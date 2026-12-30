package com.nexus.storage.saf

import com.nexus.core.models.StorageUri
import com.nexus.core.storageapi.StorageException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SafSourceRegistryTest {
    private val identity = SafSourceIdentity(
        kind = SafSourceKind.TREE,
        authority = "documents",
        documentId = "root",
        selectedUri = StorageUri("content://documents/tree/root"),
        rootUri = StorageUri("content://documents/tree/root/document/root"),
    )

    @Test
    fun persistsOnlyWhenPersistableFlagIsPresent() {
        val backend = FakeBackend()
        val registry = SafSourceRegistry(backend, { 100L })
        val modes = setOf(SafGrantMode.READ, SafGrantMode.WRITE)

        val transient = registry.register(identity, modes, persistable = false)
        assertFalse(transient.persisted)
        assertTrue(backend.taken.isEmpty())

        val persisted = registry.register(identity, modes, persistable = true)
        assertTrue(persisted.persisted)
        assertEquals(listOf(identity to modes), backend.taken)
    }

    @Test
    fun restoreUsesActualPersistedModesWithoutTakingAgain() {
        val backend = FakeBackend()
        backend.persistedGrants = listOf(
            SafPersistedGrant(identity, setOf(SafGrantMode.READ)),
        )
        val registry = SafSourceRegistry(backend, { 100L })

        val restored = registry.restore().single()

        assertTrue(restored.persisted)
        assertEquals(setOf(SafGrantMode.READ), restored.grantedModes)
        assertNull(restored.registeredAtEpochMillis)
        assertTrue(backend.taken.isEmpty())
    }

    @Test
    fun removeReleasesOnlyPersistedGrants() {
        val backend = FakeBackend()
        val registry = SafSourceRegistry(backend, { 100L })
        val modes = setOf(SafGrantMode.READ)
        val registration = registry.register(identity, modes, persistable = true)

        registry.remove(registration.sourceId)

        assertEquals(listOf(identity to modes), backend.released)
        assertTrue(registry.sources().isEmpty())

        val transient = registry.register(identity, modes, persistable = false)
        registry.remove(transient.sourceId)
        assertEquals(1, backend.released.size)
    }

    @Test
    fun differentGrantForSameSourceIsRejected() {
        val registry = SafSourceRegistry(FakeBackend(), { 100L })
        registry.register(identity, setOf(SafGrantMode.READ), persistable = false)

        assertThrows(StorageException.InvalidHandle::class.java) {
            registry.register(identity, setOf(SafGrantMode.WRITE), persistable = false)
        }
    }

    private class FakeBackend : SafPermissionBackend {
        val taken = mutableListOf<Pair<SafSourceIdentity, Set<SafGrantMode>>>()
        val released = mutableListOf<Pair<SafSourceIdentity, Set<SafGrantMode>>>()
        var persistedGrants: List<SafPersistedGrant> = emptyList()

        override fun take(identity: SafSourceIdentity, modes: Set<SafGrantMode>) {
            taken += identity to modes
        }

        override fun release(identity: SafSourceIdentity, modes: Set<SafGrantMode>) {
            released += identity to modes
        }

        override fun persistedModes(identity: SafSourceIdentity): Set<SafGrantMode>? =
            persistedGrants.firstOrNull { it.identity == identity }?.grantedModes

        override fun persisted(): List<SafPersistedGrant> = persistedGrants
    }
}
