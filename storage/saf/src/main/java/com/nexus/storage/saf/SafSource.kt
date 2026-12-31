package com.nexus.storage.saf

import com.nexus.core.models.StorageUri
import com.nexus.core.storageapi.StorageException

enum class SafSourceKind {
    TREE,
    DOCUMENT,
}

enum class SafGrantMode {
    READ,
    WRITE,
}

/** A user-authorized SAF source and the grant modes actually returned by the picker. */
data class SafSourceRegistration(
    val sourceId: String,
    val selectedUri: StorageUri,
    val kind: SafSourceKind,
    val grantedModes: Set<SafGrantMode>,
    val persisted: Boolean,
    val registeredAtEpochMillis: Long?,
)

internal data class SafSourceIdentity(
    val kind: SafSourceKind,
    val authority: String,
    val documentId: String,
    val selectedUri: StorageUri,
    val rootUri: StorageUri,
)

internal data class SafPersistedGrant(
    val identity: SafSourceIdentity,
    val grantedModes: Set<SafGrantMode>,
    val persistedTimeEpochMillis: Long? = null,
)

internal interface SafPermissionBackend {
    fun take(identity: SafSourceIdentity, modes: Set<SafGrantMode>)
    fun release(identity: SafSourceIdentity, modes: Set<SafGrantMode>)
    fun persistedModes(identity: SafSourceIdentity): Set<SafGrantMode>?
    fun persisted(): List<SafPersistedGrant>
}

internal class SafSourceRegistry(
    private val backend: SafPermissionBackend,
    private val clock: () -> Long,
) {
    private val registrations = mutableMapOf<String, SafSourceRegistration>()
    private val identities = mutableMapOf<String, SafSourceIdentity>()

    fun register(
        identity: SafSourceIdentity,
        modes: Set<SafGrantMode>,
        persistable: Boolean,
    ): SafSourceRegistration {
        require(modes.isNotEmpty()) { "At least one grant mode is required" }
        val sourceId = SafSourceIds.create(identity)
        val existing = registrations[sourceId]
        if (existing != null) {
            if (identities[sourceId] != identity || existing.grantedModes != modes) {
                throw StorageException.InvalidHandle(null, "Source is already registered with a different grant")
            }
            if (persistable && !existing.persisted) {
                backend.take(identity, modes)
                val updated = existing.copy(persisted = true, registeredAtEpochMillis = clock())
                registrations[sourceId] = updated
                return updated
            }
            return existing
        }

        if (persistable) backend.take(identity, modes)
        val registration = SafSourceRegistration(
            sourceId = sourceId,
            selectedUri = identity.selectedUri,
            kind = identity.kind,
            grantedModes = modes.toSet(),
            persisted = persistable,
            registeredAtEpochMillis = clock(),
        )
        registrations[sourceId] = registration
        identities[sourceId] = identity
        return registration
    }

    fun restore(sourceIds: Set<String>? = null): List<SafSourceRegistration> {
        val grants = backend.persisted()
            .filter { it.grantedModes.isNotEmpty() }
            .filter { grant -> sourceIds == null || SafSourceIds.create(grant.identity) in sourceIds }
        return grants.groupBy { SafSourceIds.create(it.identity) }.map { (sourceId, sourceGrants) ->
            val identity = sourceGrants.first().identity
            if (sourceGrants.any { it.identity != identity }) {
                throw StorageException.InvalidHandle(null, "Conflicting SAF identities for one source")
            }
            val existingIdentity = identities[sourceId]
            if (existingIdentity != null && existingIdentity != identity) {
                throw StorageException.InvalidHandle(null, "SAF source identity changed during restoration")
            }
            val registration = SafSourceRegistration(
                sourceId = sourceId,
                selectedUri = identity.selectedUri,
                kind = identity.kind,
                grantedModes = sourceGrants.flatMap { it.grantedModes }.toSet(),
                persisted = true,
                registeredAtEpochMillis = registrations[sourceId]?.registeredAtEpochMillis
                    ?: sourceGrants.mapNotNull { it.persistedTimeEpochMillis }.minOrNull(),
            )
            registrations[sourceId] = registration
            identities[sourceId] = identity
            registration
        }
    }

    fun unregister(sourceId: String) {
        registrations.remove(sourceId)
        identities.remove(sourceId)
    }

    fun remove(sourceId: String) {
        val registration = registrations[sourceId] ?: return
        val identity = identities.getValue(sourceId)
        if (registration.persisted) backend.release(identity, registration.grantedModes)
        unregister(sourceId)
    }

    fun registration(sourceId: String): SafSourceRegistration? = registrations[sourceId]
    fun identity(sourceId: String): SafSourceIdentity? = identities[sourceId]
    fun sources(): List<SafSourceRegistration> = registrations.values.sortedBy { it.sourceId }
}
