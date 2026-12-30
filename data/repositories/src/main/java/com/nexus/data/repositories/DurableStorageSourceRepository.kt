package com.nexus.data.repositories

import com.nexus.core.models.STORAGE_SOURCE_DESCRIPTOR_SCHEMA_VERSION
import com.nexus.core.models.StorageSourceAccessState
import com.nexus.core.models.StorageSourceDescriptor
import com.nexus.core.storageapi.ProviderOperation
import com.nexus.core.storageapi.StorageException
import com.nexus.core.storageapi.StorageSourceDescriptorStore
import com.nexus.core.storageapi.StorageSourceRepository
import com.nexus.core.storageapi.StorageSourceRestorer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

class DurableStorageSourceRepository(
    private val store: StorageSourceDescriptorStore,
    restorers: List<StorageSourceRestorer>,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : StorageSourceRepository {
    private val restorers = restorers.associateBy { it.providerId }
    private val mutex = Mutex()

    init {
        require(restorers.size == this.restorers.size) { "Duplicate storage source restorer" }
    }

    override suspend fun register(descriptor: StorageSourceDescriptor): StorageSourceDescriptor =
        mutex.withLock {
            requireSupported(descriptor)
            require(descriptor.enabled && !descriptor.removalPending) {
                "A new source must be enabled and not removal-pending"
            }
            val existing = store.find(descriptor.providerId, descriptor.sourceId)
            if (existing != null) {
                requireSupported(existing)
                requireSameIdentity(existing, descriptor)
                if (existing.removalPending) throw unknownSource(descriptor.sourceId)
            }
            val registered = restorer(descriptor.providerId).register(descriptor)
            requireSupported(registered)
            requireCompatibleIdentity(descriptor, registered)
            if (registered.removalPending) throw unknownSource(descriptor.sourceId)
            val merged = registered.copy(
                enabled = existing?.enabled ?: true,
                removalPending = false,
                registeredAtEpochMillis = existing?.registeredAtEpochMillis
                    ?: registered.registeredAtEpochMillis
                    ?: descriptor.registeredAtEpochMillis
                    ?: clock(),
                displayName = existing?.displayName ?: descriptor.displayName
                    ?: registered.displayName,
                lastSuccessfulAccessCheckEpochMillis = successfulCheck(
                    existing,
                    registered,
                ),
            )
            store.upsert(merged)
            merged
        }

    override suspend fun restore(): List<StorageSourceDescriptor> = mutex.withLock {
        val stored = store.findAll()
        stored.forEach(::requireSupported)
        val storedProviders = stored.map { it.providerId }.toSet()
        val missingRestorers = storedProviders - restorers.keys
        if (missingRestorers.isNotEmpty()) {
            throw StorageException.ProviderUnavailable(
                missingRestorers.first(),
                null,
                IOException("No storage source restorer is registered"),
            )
        }

        val restored = mutableListOf<StorageSourceDescriptor>()
        for ((providerId, restorer) in restorers) {
            val current = restorer.restore(stored.filter { it.providerId == providerId })
            current.forEach { descriptor ->
                requireSupported(descriptor)
                if (descriptor.providerId != providerId) {
                    throw StorageException.InvalidHandle(
                        null,
                        "Restorer returned a descriptor for another provider",
                    )
                }
                restored += descriptor
            }
        }

        val merged = mergeRestored(stored, restored)
        store.replaceAll(merged)
        merged.sortedWith(compareBy({ it.providerId }, { it.sourceId }))
    }

    override suspend fun sources(providerId: String?): List<StorageSourceDescriptor> =
        store.findAll(providerId).sortedWith(compareBy({ it.providerId }, { it.sourceId }))

    override suspend fun refreshAccess(providerId: String, sourceId: String): StorageSourceDescriptor =
        mutex.withLock {
            val descriptor = requireSource(providerId, sourceId)
            if (descriptor.removalPending) throw unknownSource(sourceId)
            try {
                val current = restorer(providerId).refreshAccess(descriptor)
                requireSupported(current)
                requireSameIdentity(descriptor, current)
                val merged = current.copy(
                    enabled = descriptor.enabled,
                    removalPending = false,
                    registeredAtEpochMillis = descriptor.registeredAtEpochMillis,
                    displayName = descriptor.displayName ?: current.displayName,
                    lastSuccessfulAccessCheckEpochMillis = successfulCheck(descriptor, current),
                )
                store.upsert(merged)
                merged
            } catch (error: StorageException) {
                updateFailedAccess(descriptor, error)
                throw error
            }
        }

    override suspend fun setEnabled(
        providerId: String,
        sourceId: String,
        enabled: Boolean,
    ): StorageSourceDescriptor = mutex.withLock {
        val descriptor = requireSource(providerId, sourceId)
        if (descriptor.removalPending) throw unknownSource(sourceId)
        if (descriptor.enabled == enabled) return@withLock descriptor
        try {
            val current = restorer(providerId).setEnabled(descriptor, enabled)
            requireSupported(current)
            requireSameIdentity(descriptor, current)
            val merged = current.copy(
                enabled = enabled,
                removalPending = false,
                registeredAtEpochMillis = descriptor.registeredAtEpochMillis,
                displayName = descriptor.displayName ?: current.displayName,
                lastSuccessfulAccessCheckEpochMillis = successfulCheck(descriptor, current),
            )
            store.upsert(merged)
            merged
        } catch (error: StorageException) {
            updateFailedAccess(descriptor, error)
            throw error
        }
    }

    override suspend fun remove(providerId: String, sourceId: String) = mutex.withLock {
        val descriptor = store.find(providerId, sourceId) ?: return@withLock
        if (!descriptor.removalPending) {
            store.upsert(
                descriptor.copy(
                    enabled = false,
                    removalPending = true,
                ),
            )
        }
        val pending = store.find(providerId, sourceId) ?: descriptor.copy(
            enabled = false,
            removalPending = true,
        )
        restorer(providerId).remove(pending)
        store.delete(providerId, sourceId)
        Unit
    }

    private suspend fun requireSource(providerId: String, sourceId: String): StorageSourceDescriptor =
        store.find(providerId, sourceId) ?: throw unknownSource(sourceId)

    private fun restorer(providerId: String): StorageSourceRestorer = restorers[providerId]
        ?: throw StorageException.UnsupportedOperation(
            ProviderOperation.QUERY_METADATA,
            null,
            IOException("No storage source restorer is registered for $providerId"),
        )

    private fun requireSupported(descriptor: StorageSourceDescriptor) {
        if (descriptor.schemaVersion != STORAGE_SOURCE_DESCRIPTOR_SCHEMA_VERSION) {
            throw StorageException.InvalidHandle(
                null,
                "Unsupported storage source descriptor schema: ${descriptor.schemaVersion}",
            )
        }
    }

    private fun requireSameIdentity(
        expected: StorageSourceDescriptor,
        actual: StorageSourceDescriptor,
    ) {
        if (expected.providerId != actual.providerId ||
            expected.sourceId != actual.sourceId ||
            expected.kind != actual.kind ||
            expected.category != actual.category ||
            expected.volumeId != actual.volumeId
        ) {
            throw StorageException.InvalidHandle(
                null,
                "Storage source identity changed during restoration",
            )
        }
    }

    private fun requireCompatibleIdentity(
        requested: StorageSourceDescriptor,
        actual: StorageSourceDescriptor,
    ) {
        if (requested.providerId != actual.providerId ||
            requested.sourceId != actual.sourceId ||
            requested.kind != actual.kind ||
            requested.category != null && requested.category != actual.category ||
            requested.volumeId != null && requested.volumeId != actual.volumeId
        ) {
            throw StorageException.InvalidHandle(
                null,
                "Storage source registration identity mismatch",
            )
        }
    }

    private fun mergeRestored(
        stored: List<StorageSourceDescriptor>,
        restored: List<StorageSourceDescriptor>,
    ): List<StorageSourceDescriptor> {
        val storedByKey = stored.associateBy { it.providerId to it.sourceId }
        val restoredKeys = mutableSetOf<Pair<String, String>>()
        val merged = mutableListOf<StorageSourceDescriptor>()

        for (current in restored) {
            val key = current.providerId to current.sourceId
            if (!restoredKeys.add(key)) {
                throw StorageException.InvalidHandle(null, "Duplicate restored storage source")
            }
            val previous = storedByKey[key]
            if (previous != null) {
                requireSameIdentity(previous, current)
                if (previous.removalPending) {
                    merged += previous
                } else {
                    merged += current.copy(
                        enabled = previous.enabled,
                        removalPending = false,
                        registeredAtEpochMillis = previous.registeredAtEpochMillis
                            ?: current.registeredAtEpochMillis
                            ?: clock(),
                        displayName = previous.displayName ?: current.displayName,
                        lastSuccessfulAccessCheckEpochMillis = successfulCheck(previous, current),
                    )
                }
            } else {
                if (current.removalPending) throw unknownSource(current.sourceId)
                merged += current.copy(
                    enabled = true,
                    removalPending = false,
                    registeredAtEpochMillis = current.registeredAtEpochMillis ?: clock(),
                    lastSuccessfulAccessCheckEpochMillis = successfulCheck(null, current),
                )
            }
        }

        for (previous in stored) {
            val key = previous.providerId to previous.sourceId
            if (key !in restoredKeys) {
                merged += if (previous.removalPending) {
                    previous
                } else {
                    previous.copy(lastAccessState = StorageSourceAccessState.TEMPORARILY_UNAVAILABLE)
                }
            }
        }
        return merged
    }

    private fun successfulCheck(
        previous: StorageSourceDescriptor?,
        current: StorageSourceDescriptor,
    ): Long? = if (current.lastAccessState == StorageSourceAccessState.ACCESSIBLE) {
        current.lastSuccessfulAccessCheckEpochMillis ?: clock()
    } else {
        previous?.lastSuccessfulAccessCheckEpochMillis
    }

    private suspend fun updateFailedAccess(
        descriptor: StorageSourceDescriptor,
        error: StorageException,
    ) {
        val state = when (error) {
            is StorageException.PermissionRevoked -> StorageSourceAccessState.PERMISSION_REVOKED
            is StorageException.PermissionDenied -> StorageSourceAccessState.PERMISSION_DENIED
            is StorageException.UnsupportedOperation -> StorageSourceAccessState.UNSUPPORTED
            is StorageException.NotFound,
            is StorageException.ProviderUnavailable,
            is StorageException.ReadFailure,
            is StorageException.WriteFailure,
            -> StorageSourceAccessState.TEMPORARILY_UNAVAILABLE
            else -> null
        } ?: return
        try {
            store.upsert(descriptor.copy(lastAccessState = state))
        } catch (cancellation: CancellationException) {
            cancellation.addSuppressed(error)
            throw cancellation
        } catch (updateFailure: Throwable) {
            if (updateFailure !== error) error.addSuppressed(updateFailure)
        }
    }

    private fun unknownSource(sourceId: String) =
        StorageException.InvalidHandle(null, "Unknown storage source: $sourceId")
}
