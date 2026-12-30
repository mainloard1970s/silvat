package com.nexus.storage.mediastore

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.nexus.core.storageapi.AccessRequirement

enum class MediaStoreOperation {
    READ,
    CREATE,
    MODIFY,
    DELETE,
}

enum class MediaStorePermissionStatus {
    GRANTED,
    SELECTED_ONLY,
    DENIED,
    REVOKED,
    USER_APPROVAL_REQUIRED,
    UNSUPPORTED,
}

data class MediaStorePermissionState(
    val status: MediaStorePermissionStatus,
    val requiredPermissions: Set<String> = emptySet(),
    val selectedPermission: String? = null,
    val requirement: AccessRequirement? = null,
) {
    val isReadGranted: Boolean
        get() = status == MediaStorePermissionStatus.GRANTED ||
            status == MediaStorePermissionStatus.SELECTED_ONLY
}

internal class MediaStorePermissionManager(
    private val apiLevel: Int,
    private val permissionChecker: (String) -> Int,
) {
    constructor(
        context: Context,
        apiLevel: Int = Build.VERSION.SDK_INT,
    ) : this(apiLevel, { permission -> context.checkSelfPermission(permission) })

    private val observedGrants = mutableMapOf<MediaStoreCollection, Boolean>()
    private val revokedCollections = mutableSetOf<MediaStoreCollection>()

    @Synchronized
    fun state(collection: MediaStoreCollection, operation: MediaStoreOperation): MediaStorePermissionState {
        if (collection == MediaStoreCollection.DOWNLOADS && apiLevel >= 33) {
            return MediaStorePermissionState(
                MediaStorePermissionStatus.UNSUPPORTED,
                requirement = AccessRequirement.CompleteUserAction(
                    "Downloads collection access is not available with granular media permissions",
                ),
            )
        }
        return when (operation) {
            MediaStoreOperation.READ -> readState(collection)
            MediaStoreOperation.CREATE -> createState()
            MediaStoreOperation.MODIFY, MediaStoreOperation.DELETE -> mutationState()
        }
    }

    private fun readState(collection: MediaStoreCollection): MediaStorePermissionState {
        val required = readPermission(collection) ?: return MediaStorePermissionState(
            MediaStorePermissionStatus.UNSUPPORTED,
            requirement = AccessRequirement.GrantPermission,
        )
        if (isGranted(required)) return granted(collection, required)

        val selected = selectedPermission(collection)
        if (selected != null && isGranted(selected)) {
            observedGrants[collection] = true
            revokedCollections.remove(collection)
            return MediaStorePermissionState(
                MediaStorePermissionStatus.SELECTED_ONLY,
                requiredPermissions = setOf(required),
                selectedPermission = selected,
            )
        }
        return denied(collection, required, selected)
    }

    private fun createState(): MediaStorePermissionState {
        if (apiLevel >= 29) {
            return MediaStorePermissionState(MediaStorePermissionStatus.GRANTED)
        }
        return legacyMutationState()
    }

    private fun mutationState(): MediaStorePermissionState {
        if (apiLevel >= 30) {
            return MediaStorePermissionState(
                MediaStorePermissionStatus.USER_APPROVAL_REQUIRED,
                requirement = AccessRequirement.CompleteUserAction(
                    "Approve the MediaStore write or delete request",
                ),
            )
        }
        return legacyMutationState()
    }

    private fun legacyMutationState(): MediaStorePermissionState {
        val required = Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (isGranted(required)) {
            return MediaStorePermissionState(
                MediaStorePermissionStatus.GRANTED,
                requiredPermissions = setOf(required),
            )
        }
        return MediaStorePermissionState(
            MediaStorePermissionStatus.DENIED,
            requiredPermissions = setOf(required),
            requirement = AccessRequirement.GrantPermission,
        )
    }

    private fun readPermission(collection: MediaStoreCollection): String? = when {
        apiLevel >= 33 -> when (collection) {
            MediaStoreCollection.IMAGES -> READ_MEDIA_IMAGES
            MediaStoreCollection.VIDEO -> READ_MEDIA_VIDEO
            MediaStoreCollection.AUDIO -> READ_MEDIA_AUDIO
            MediaStoreCollection.DOWNLOADS -> null
        }
        else -> Manifest.permission.READ_EXTERNAL_STORAGE
    }

    private fun selectedPermission(collection: MediaStoreCollection): String? {
        if (apiLevel < 34) return null
        return when (collection) {
            MediaStoreCollection.IMAGES, MediaStoreCollection.VIDEO -> READ_MEDIA_VISUAL_USER_SELECTED
            else -> null
        }
    }

    private fun granted(collection: MediaStoreCollection, required: String): MediaStorePermissionState {
        observedGrants[collection] = true
        revokedCollections.remove(collection)
        return MediaStorePermissionState(
            MediaStorePermissionStatus.GRANTED,
            requiredPermissions = setOf(required),
            selectedPermission = selectedPermission(collection),
        )
    }

    private fun denied(
        collection: MediaStoreCollection,
        required: String,
        selected: String?,
    ): MediaStorePermissionState {
        val wasGranted = observedGrants[collection] == true
        val wasRevoked = revokedCollections.contains(collection)
        observedGrants[collection] = false
        if (wasGranted || wasRevoked) revokedCollections += collection
        return MediaStorePermissionState(
            if (wasGranted || wasRevoked) MediaStorePermissionStatus.REVOKED else MediaStorePermissionStatus.DENIED,
            requiredPermissions = setOf(required),
            selectedPermission = selected,
            requirement = AccessRequirement.GrantPermission,
        )
    }

    private fun isGranted(permission: String): Boolean =
        permissionChecker(permission) == PackageManager.PERMISSION_GRANTED

    private companion object {
        const val READ_MEDIA_IMAGES = "android.permission.READ_MEDIA_IMAGES"
        const val READ_MEDIA_VIDEO = "android.permission.READ_MEDIA_VIDEO"
        const val READ_MEDIA_AUDIO = "android.permission.READ_MEDIA_AUDIO"
        const val READ_MEDIA_VISUAL_USER_SELECTED = "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
    }
}
