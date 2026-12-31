package com.nexus.app

import android.content.Context
import com.nexus.data.database.NexusDatabase
import com.nexus.data.database.SqliteStorageSourceDescriptorStore
import com.nexus.data.repositories.DurableStorageSourceRepository
import com.nexus.storage.mediastore.MediaStoreStorageSourceRestorer
import com.nexus.storage.saf.SafStorageSourceRestorer

class AppContainer(context: Context) {
    private val database = NexusDatabase(context.applicationContext)
    private val store = SqliteStorageSourceDescriptorStore(database)

    internal val safRestorer = SafStorageSourceRestorer(context.applicationContext)
    internal val mediaStoreRestorer = MediaStoreStorageSourceRestorer(context.applicationContext)

    val sourceRepository = DurableStorageSourceRepository(
        store,
        listOf(safRestorer, mediaStoreRestorer),
    )
    val startupRestoration = StartupSourceRestoration(sourceRepository)

    suspend fun close() = database.close()
}
