package com.nexus.storage.mediastore

import android.content.Context
import com.nexus.core.models.StorageSourceAccessState
import com.nexus.core.models.StorageSourceDescriptor
import com.nexus.core.models.StorageSourceKind
import com.nexus.core.storageapi.StorageException
import com.nexus.core.storageapi.StorageSourceRestorer

class MediaStoreStorageSourceRestorer internal constructor(
    private val provider: MediaStoreStorageProvider,
    private val clock: () -> Long,
) : StorageSourceRestorer {
    constructor(context: Context) : this(
        MediaStoreStorageProvider(context),
        { System.currentTimeMillis() },
    )

    override val providerId: String = MEDIA_STORE_PROVIDER_ID

    override suspend fun register(descriptor: StorageSourceDescriptor): StorageSourceDescriptor {
        requireDescriptor(descriptor)
        val collection = collection(descriptor)
        verifySourceId(descriptor, collection)
        val registration = provider.registerSource(collection, descriptor.volumeId)
        verifyRegistration(descriptor, registration)
        val registered = descriptor.copy(
            category = registration.collection.name,
            volumeId = registration.volumeId,
        )
        return withAccess(registered, readState(collection))
    }

    override suspend fun restore(
        descriptors: List<StorageSourceDescriptor>,
    ): List<StorageSourceDescriptor> = descriptors.map { refreshAccess(it) }

    override suspend fun refreshAccess(
        descriptor: StorageSourceDescriptor,
    ): StorageSourceDescriptor {
        requireDescriptor(descriptor)
        val collection = collection(descriptor)
        verifySourceId(descriptor, collection)
        if (!descriptor.enabled || descriptor.removalPending) {
            provider.unregisterSource(descriptor.sourceId)
        }
        if (descriptor.removalPending) return descriptor

        if (descriptor.enabled) {
            verifyNoConflictingRegistration(descriptor, collection)
            val registration = try {
                provider.registerSource(collection, descriptor.volumeId)
            } catch (error: StorageException.InvalidHandle) {
                provider.unregisterSource(descriptor.sourceId)
                return withAccess(descriptor, StorageSourceAccessState.TEMPORARILY_UNAVAILABLE)
            }
            verifyRegistration(descriptor, registration)
        }
        return withAccess(descriptor, readState(collection))
    }

    override suspend fun setEnabled(
        descriptor: StorageSourceDescriptor,
        enabled: Boolean,
    ): StorageSourceDescriptor {
        requireDescriptor(descriptor)
        if (!enabled) {
            provider.unregisterSource(descriptor.sourceId)
            return descriptor.copy(lastAccessState = StorageSourceAccessState.UNKNOWN)
        }
        return register(descriptor.copy(enabled = true))
    }

    override suspend fun remove(descriptor: StorageSourceDescriptor) {
        requireDescriptor(descriptor)
        provider.unregisterSource(descriptor.sourceId)
    }

    private suspend fun readState(collection: MediaStoreCollection): StorageSourceAccessState {
        val state = provider.permissionState(collection, MediaStoreOperation.READ)
        return when (state.status) {
            MediaStorePermissionStatus.GRANTED,
            MediaStorePermissionStatus.SELECTED_ONLY,
            -> StorageSourceAccessState.ACCESSIBLE
            MediaStorePermissionStatus.DENIED -> StorageSourceAccessState.PERMISSION_DENIED
            MediaStorePermissionStatus.REVOKED -> StorageSourceAccessState.PERMISSION_REVOKED
            MediaStorePermissionStatus.USER_APPROVAL_REQUIRED ->
                StorageSourceAccessState.REAUTHORIZATION_REQUIRED
            MediaStorePermissionStatus.UNSUPPORTED -> StorageSourceAccessState.UNSUPPORTED
        }
    }

    private fun withAccess(
        descriptor: StorageSourceDescriptor,
        state: StorageSourceAccessState,
    ): StorageSourceDescriptor = descriptor.copy(
        lastAccessState = state,
        lastSuccessfulAccessCheckEpochMillis = if (state == StorageSourceAccessState.ACCESSIBLE) {
            clock()
        } else {
            descriptor.lastSuccessfulAccessCheckEpochMillis
        },
    )

    private fun verifySourceId(
        descriptor: StorageSourceDescriptor,
        collection: MediaStoreCollection,
    ) {
        val volumeId = descriptor.volumeId
        if (volumeId != null && MediaStoreSourceIds.create(collection, volumeId) != descriptor.sourceId) {
            throw StorageException.InvalidHandle(null, "MediaStore source ID does not match its identity")
        }
    }

    private fun verifyNoConflictingRegistration(
        descriptor: StorageSourceDescriptor,
        collection: MediaStoreCollection,
    ) {
        val existing = provider.sources().firstOrNull { it.sourceId == descriptor.sourceId }
        if (existing != null && (
                existing.collection != collection ||
                    descriptor.volumeId != null && existing.volumeId != descriptor.volumeId
                )
        ) {
            throw StorageException.InvalidHandle(null, "MediaStore source identity conflict")
        }
    }

    private fun verifyRegistration(
        descriptor: StorageSourceDescriptor,
        registration: MediaStoreSourceRegistration,
    ) {
        if (registration.sourceId != descriptor.sourceId ||
            registration.collection != collection(descriptor) ||
            descriptor.volumeId != null && registration.volumeId != descriptor.volumeId
        ) {
            throw StorageException.InvalidHandle(
                null,
                "MediaStore source registration identity mismatch",
            )
        }
    }

    private fun collection(descriptor: StorageSourceDescriptor): MediaStoreCollection {
        val category = descriptor.category
            ?: throw StorageException.InvalidHandle(null, "MediaStore collection is missing")
        return try {
            MediaStoreCollection.valueOf(category)
        } catch (error: IllegalArgumentException) {
            throw StorageException.InvalidHandle(null, "Unknown MediaStore collection", error)
        }
    }

    private fun requireDescriptor(descriptor: StorageSourceDescriptor) {
        if (descriptor.providerId != providerId || descriptor.kind != StorageSourceKind.COLLECTION) {
            throw StorageException.InvalidHandle(null, "Descriptor belongs to another source type")
        }
    }
}
