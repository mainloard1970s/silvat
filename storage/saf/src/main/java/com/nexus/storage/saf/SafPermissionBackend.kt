package com.nexus.storage.saf

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.nexus.core.storageapi.StorageException

internal class ContentResolverSafPermissionBackend(
    context: Context,
    private val mapper: SafUriMapper,
) : SafPermissionBackend {
    private val resolver = context.contentResolver

    override fun take(identity: SafSourceIdentity, modes: Set<SafGrantMode>) {
        resolver.takePersistableUriPermission(
            Uri.parse(identity.selectedUri.value),
            modes.toFlags(),
        )
    }

    override fun release(identity: SafSourceIdentity, modes: Set<SafGrantMode>) {
        resolver.releasePersistableUriPermission(
            Uri.parse(identity.selectedUri.value),
            modes.toFlags(),
        )
    }

    override fun persistedModes(identity: SafSourceIdentity): Set<SafGrantMode>? {
        val expected = Uri.parse(identity.selectedUri.value)
        val modes = resolver.persistedUriPermissions
            .filter { it.uri == expected }
            .flatMap { permission ->
                buildSet {
                    if (permission.isReadPermission) add(SafGrantMode.READ)
                    if (permission.isWritePermission) add(SafGrantMode.WRITE)
                }
            }
            .toSet()
        return modes.ifEmpty { null }
    }

    override fun persisted(): List<SafPersistedGrant> {
        return resolver.persistedUriPermissions.mapNotNull { permission ->
            val identity = try {
                mapper.inspectSelected(permission.uri)
            } catch (error: IllegalArgumentException) {
                null
            } catch (error: StorageException) {
                null
            }
            val modes = buildSet {
                if (permission.isReadPermission) add(SafGrantMode.READ)
                if (permission.isWritePermission) add(SafGrantMode.WRITE)
            }
            if (identity == null || modes.isEmpty()) {
                null
            } else {
                SafPersistedGrant(
                    identity = identity,
                    grantedModes = modes,
                    persistedTimeEpochMillis = permission.persistedTime.takeIf { it >= 0 },
                )
            }
        }
    }

    private fun Set<SafGrantMode>.toFlags(): Int = fold(0) { flags, mode ->
        flags or when (mode) {
            SafGrantMode.READ -> Intent.FLAG_GRANT_READ_URI_PERMISSION
            SafGrantMode.WRITE -> Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        }
    }
}
