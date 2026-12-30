package com.nexus.app

import com.nexus.core.models.StorageSourceDescriptor
import com.nexus.core.storageapi.StorageSourceRepository
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class StartupSourceRestoration(
    internal val repository: StorageSourceRepository,
) {
    private val restorationMutex = Mutex()

    suspend fun restore(): List<StorageSourceDescriptor> = restorationMutex.withLock {
        repository.restore()
    }
}
