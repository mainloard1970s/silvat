package com.nexus.data.repositories

import android.content.Context
import com.nexus.core.models.StorageSourceAccessState
import com.nexus.core.models.StorageSourceDescriptor
import com.nexus.core.models.StorageSourceKind
import com.nexus.core.storageapi.StorageSourceRestorer
import com.nexus.data.database.NexusDatabase
import com.nexus.data.database.SqliteStorageSourceDescriptorStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DurableStorageSourceRepositoryIntegrationTest {
    private lateinit var context: Context
    private lateinit var database: NexusDatabase
    private lateinit var store: SqliteStorageSourceDescriptorStore

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(TEST_DATABASE)
        database = NexusDatabase(context)
        store = SqliteStorageSourceDescriptorStore(database)
    }

    @After
    fun tearDown() {
        runBlocking { database.close() }
        context.deleteDatabase(TEST_DATABASE)
    }

    @Test
    fun sqliteDescriptorSurvivesRepositoryRecreation() = runBlocking {
        val firstRestorer = FakeRestorer()
        val first = DurableStorageSourceRepository(store, listOf(firstRestorer), { 1_000L })
        first.register(descriptor())

        database.close()
        database = NexusDatabase(context)
        store = SqliteStorageSourceDescriptorStore(database)
        val recreatedRestorer = FakeRestorer()
        val recreated = DurableStorageSourceRepository(store, listOf(recreatedRestorer), { 2_000L })

        val restored = recreated.restore().single()

        assertEquals("source", restored.sourceId)
        assertEquals(StorageSourceAccessState.ACCESSIBLE, restored.lastAccessState)
        assertTrue(recreatedRestorer.registered.contains("source"))
        assertEquals(1, recreated.sources().size)
    }

    private fun descriptor() = StorageSourceDescriptor(
        sourceId = "source",
        providerId = "media-store",
        kind = StorageSourceKind.COLLECTION,
        category = "IMAGES",
        volumeId = "external_primary",
        registeredAtEpochMillis = 100L,
        lastAccessState = StorageSourceAccessState.UNKNOWN,
    )

    private class FakeRestorer : StorageSourceRestorer {
        val registered = mutableSetOf<String>()
        override val providerId: String = "media-store"

        override suspend fun register(descriptor: StorageSourceDescriptor): StorageSourceDescriptor {
            registered += descriptor.sourceId
            return descriptor.copy(lastAccessState = StorageSourceAccessState.ACCESSIBLE)
        }

        override suspend fun restore(
            descriptors: List<StorageSourceDescriptor>,
        ): List<StorageSourceDescriptor> = descriptors.map { descriptor ->
            if (descriptor.enabled) registered += descriptor.sourceId
            descriptor.copy(lastAccessState = StorageSourceAccessState.ACCESSIBLE)
        }

        override suspend fun refreshAccess(
            descriptor: StorageSourceDescriptor,
        ): StorageSourceDescriptor = descriptor.copy(
            lastAccessState = StorageSourceAccessState.ACCESSIBLE,
        )

        override suspend fun setEnabled(
            descriptor: StorageSourceDescriptor,
            enabled: Boolean,
        ): StorageSourceDescriptor {
            if (enabled) registered += descriptor.sourceId else registered -= descriptor.sourceId
            return descriptor
        }

        override suspend fun remove(descriptor: StorageSourceDescriptor) {
            registered -= descriptor.sourceId
        }
    }

    private companion object {
        const val TEST_DATABASE = "nexus-storage.db"
    }
}
