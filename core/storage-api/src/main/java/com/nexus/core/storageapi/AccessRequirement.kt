package com.nexus.core.storageapi

import com.nexus.core.models.StorageUri

/** Provider-independent information about access the user may need to restore. */
sealed interface AccessRequirement {
    data object GrantPermission : AccessRequirement

    data class ReauthorizeUri(val uri: StorageUri) : AccessRequirement

    data class CompleteUserAction(val description: String) : AccessRequirement
}
