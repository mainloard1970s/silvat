package com.nexus.storage.saf

import com.nexus.core.models.CapabilityState
import com.nexus.core.models.FileCapabilities
import com.nexus.core.models.FileHandle
import com.nexus.core.models.FileMetadata

internal data class SafCapabilityFlags(
    val writeSupported: Boolean,
    val deleteSupported: Boolean,
    val renameSupported: Boolean,
    val createSupported: Boolean,
)

internal data class SafDocumentSnapshot(
    val documentId: String? = null,
    val displayName: String? = null,
    val mimeType: String? = null,
    val sizeBytes: Long? = null,
    val lastModifiedEpochMillis: Long? = null,
    val createdEpochMillis: Long? = null,
    val isDirectory: Boolean? = null,
    val capabilityFlags: SafCapabilityFlags? = null,
)

internal object SafMetadataMapper {
    fun toMetadata(
        handle: FileHandle,
        snapshot: SafDocumentSnapshot,
        canRead: Boolean,
    ): FileMetadata {
        val isDirectory = snapshot.isDirectory ?: handle.isDirectory
        val mappedHandle = if (isDirectory == handle.isDirectory) handle else handle.copy(isDirectory = isDirectory)
        val flags = snapshot.capabilityFlags
        val capabilities = FileCapabilities(
            read = if (canRead) CapabilityState.SUPPORTED else CapabilityState.UNKNOWN,
            write = flags.state(flags?.writeSupported),
            rename = flags.state(flags?.renameSupported),
            delete = flags.state(flags?.deleteSupported),
        )
        return FileMetadata(
            handle = mappedHandle,
            displayName = snapshot.displayName?.takeIf { it.isNotBlank() },
            mimeType = snapshot.mimeType?.takeIf { it.isNotBlank() },
            sizeBytes = snapshot.sizeBytes?.takeIf { it >= 0 },
            lastModifiedEpochMillis = snapshot.lastModifiedEpochMillis?.takeIf { it > 0 },
            createdEpochMillis = snapshot.createdEpochMillis?.takeIf { it > 0 },
            capabilities = capabilities,
        )
    }

    private fun SafCapabilityFlags?.state(supported: Boolean?): CapabilityState {
        if (this == null || supported == null) return CapabilityState.UNKNOWN
        return if (supported) CapabilityState.SUPPORTED else CapabilityState.UNSUPPORTED
    }
}
