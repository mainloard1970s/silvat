package com.nexus.storage.saf

import android.content.Context
import com.nexus.core.models.STORAGE_SOURCE_DESCRIPTOR_SCHEMA_VERSION
import com.nexus.core.models.StorageSourceAccessState
import com.nexus.core.models.StorageSourceDescriptor
import com.nexus.core.models.StorageSourceKind
import com.nexus.core.storageapi.AccessRequirement
import com.nexus.core.storageapi.StorageException
import com.nexus.core.storageapi.StorageSourceRestorer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class SafStorageSourceRestorer internal constructor(
    private val permissions: SafPermissionManager,
    private val provider: SafStorageProvider,
    private val clock: () -> Long,
) : StorageSourceRestorer {
    constructor(context: Context) : this(context, SafPermissionManager(context))

    private constructor(
        context: Context,
        permissions: SafPermissionManager,
    ) : this(
        permissions,
        SafStorageProvider(context, permissions),
        { System.currentTimeMillis() },
    )

    override val providerId: String = SAF_PROVIDER_ID

    override suspend fun register(descriptor: StorageSourceDescriptor): StorageSourceDescriptor {
        requireDescriptor(descriptor)
        val registration = permissions.restorePersistedSources(setOf(descriptor.sourceId))
            .firstOrNull { it.sourceId == descriptor.sourceId }
            ?: throw StorageException.PermissionDenied(
                null,
                AccessRequirement.CompleteUserAction("Grant persistable access to this SAF source"),
            )
        validateRegistration(descriptor, registration)
        return verify(descriptor, registration)
    }

    override suspend fun restore(
        descriptors: List<StorageSourceDescriptor>,
    ): List<StorageSourceDescriptor> {
        val actual = permissions.restorePersistedSources()
        val actualById = actual.associateBy { it.sourceId }
        val storedIds = descriptors.map { it.sourceId }.toSet()
        val restored = mutableListOf<StorageSourceDescriptor>()

        for (descriptor in descriptors) {
            requireDescriptor(descriptor)
            if (descriptor.removalPending) {
                permissions.unregisterSource(descriptor.sourceId)
                restored += descriptor
                continue
            }
            val registration = actualById[descriptor.sourceId]
            if (registration == null) {
                permissions.unregisterSource(descriptor.sourceId)
                restored += descriptor.copy(
                    lastAccessState = StorageSourceAccessState.PERMISSION_REVOKED,
                )
                continue
            }
            validateRegistration(descriptor, registration)
            if (descriptor.enabled) {
                restored += verify(descriptor, registration)
            } else {
                permissions.unregisterSource(descriptor.sourceId)
                restored += withAccess(
                    descriptorFromRegistration(descriptor, registration),
                    stateFromModes(registration),
                )
            }
        }

        for (registration in actual) {
            if (registration.sourceId !in storedIds) {
                restored += verify(descriptorFromRegistration(null, registration), registration)
            }
        }
        return restored
    }

    override suspend fun refreshAccess(
        descriptor: StorageSourceDescriptor,
    ): StorageSourceDescriptor {
        requireDescriptor(descriptor)
        if (descriptor.removalPending) return descriptor
        val registration = permissions.restorePersistedSources(setOf(descriptor.sourceId))
            .firstOrNull { it.sourceId == descriptor.sourceId }
        if (registration == null) {
            permissions.unregisterSource(descriptor.sourceId)
            return withAccess(descriptor, StorageSourceAccessState.PERMISSION_REVOKED)
        }
        validateRegistration(descriptor, registration)
        if (!descriptor.enabled) {
            permissions.unregisterSource(descriptor.sourceId)
            return withAccess(
                descriptorFromRegistration(descriptor, registration),
                stateFromModes(registration),
            )
        }
        return verify(descriptor, registration)
    }

    override suspend fun setEnabled(
        descriptor: StorageSourceDescriptor,
        enabled: Boolean,
    ): StorageSourceDescriptor {
        requireDescriptor(descriptor)
        if (!enabled) {
            permissions.unregisterSource(descriptor.sourceId)
            return descriptor.copy(lastAccessState = StorageSourceAccessState.UNKNOWN)
        }
        return register(descriptor.copy(enabled = true))
    }

    override suspend fun remove(descriptor: StorageSourceDescriptor) {
        requireDescriptor(descriptor)
        val actual = permissions.restorePersistedSources(setOf(descriptor.sourceId))
        if (actual.isEmpty()) {
            permissions.unregisterSource(descriptor.sourceId)
        } else {
            permissions.removeSource(descriptor.sourceId)
        }
    }

    private suspend fun verify(
        descriptor: StorageSourceDescriptor,
        registration: SafSourceRegistration,
    ): StorageSourceDescriptor {
        val modeState = stateFromModes(registration)
        if (modeState != StorageSourceAccessState.ACCESSIBLE) {
            return withAccess(descriptorFromRegistration(descriptor, registration), modeState)
        }
        val state = try {
            provider.rootHandle(registration.sourceId)
            StorageSourceAccessState.ACCESSIBLE
        } catch (error: StorageException) {
            when (error) {
                is StorageException.PermissionRevoked -> StorageSourceAccessState.PERMISSION_REVOKED
                is StorageException.PermissionDenied -> StorageSourceAccessState.REAUTHORIZATION_REQUIRED
                is StorageException.NotFound,
                is StorageException.ProviderUnavailable,
                is StorageException.ReadFailure,
                -> StorageSourceAccessState.TEMPORARILY_UNAVAILABLE
                is StorageException.UnsupportedOperation -> StorageSourceAccessState.UNSUPPORTED
                else -> throw error
            }
        }
        return withAccess(descriptorFromRegistration(descriptor, registration), state)
    }

    private suspend fun stateFromModes(registration: SafSourceRegistration): StorageSourceAccessState {
        val identity = permissions.identity(registration.sourceId)
            ?: return StorageSourceAccessState.PERMISSION_REVOKED
        val persisted = withContext(Dispatchers.IO) { permissions.persistedModes(identity) }
        return when {
            persisted.isNullOrEmpty() -> StorageSourceAccessState.PERMISSION_REVOKED
            SafGrantMode.READ !in registration.grantedModes || SafGrantMode.READ !in persisted ->
                StorageSourceAccessState.REAUTHORIZATION_REQUIRED
            else -> StorageSourceAccessState.ACCESSIBLE
        }
    }

    private fun descriptorFromRegistration(
        existing: StorageSourceDescriptor?,
        registration: SafSourceRegistration,
    ): StorageSourceDescriptor {
        val identity = permissions.identity(registration.sourceId)
            ?: throw StorageException.InvalidHandle(null, "SAF source identity is unavailable")
        return StorageSourceDescriptor(
            sourceId = registration.sourceId,
            providerId = providerId,
            kind = when (registration.kind) {
                SafSourceKind.TREE -> StorageSourceKind.TREE
                SafSourceKind.DOCUMENT -> StorageSourceKind.DOCUMENT
            },
            category = identity.authority,
            volumeId = null,
            displayName = existing?.displayName,
            registeredAtEpochMillis = registration.registeredAtEpochMillis
                ?: existing?.registeredAtEpochMillis,
            lastSuccessfulAccessCheckEpochMillis = existing?.lastSuccessfulAccessCheckEpochMillis,
            lastAccessState = existing?.lastAccessState ?: StorageSourceAccessState.UNKNOWN,
            enabled = existing?.enabled ?: true,
            removalPending = existing?.removalPending ?: false,
            schemaVersion = STORAGE_SOURCE_DESCRIPTOR_SCHEMA_VERSION,
        )
    }

    private fun validateRegistration(
        descriptor: StorageSourceDescriptor,
        registration: SafSourceRegistration,
    ) {
        val identity = permissions.identity(registration.sourceId)
            ?: throw StorageException.InvalidHandle(null, "SAF source identity is unavailable")
        val kind = when (registration.kind) {
            SafSourceKind.TREE -> StorageSourceKind.TREE
            SafSourceKind.DOCUMENT -> StorageSourceKind.DOCUMENT
        }
        if (registration.sourceId != descriptor.sourceId ||
            kind != descriptor.kind ||
            descriptor.volumeId != null ||
            descriptor.category != null && descriptor.category != identity.authority
        ) {
            throw StorageException.InvalidHandle(null, "SAF source registration identity mismatch")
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

    private fun requireDescriptor(descriptor: StorageSourceDescriptor) {
        if (descriptor.providerId != providerId ||
            descriptor.kind !in setOf(StorageSourceKind.TREE, StorageSourceKind.DOCUMENT) ||
            descriptor.volumeId != null
        ) {
            throw StorageException.InvalidHandle(null, "Descriptor belongs to another source type")
        }
    }
}
