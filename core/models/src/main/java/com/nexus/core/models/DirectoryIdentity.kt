package com.nexus.core.models

enum class DirectoryIdentityKind {
    SOURCE_ROOT,
    PROVIDER_DIRECTORY,
    LOCATION_ONLY,
    UNKNOWN,
}

data class DirectoryIdentity(
    val providerId: String,
    val sourceId: String,
    val volumeId: String? = null,
    val providerDirectoryId: String? = null,
    val kind: DirectoryIdentityKind = DirectoryIdentityKind.UNKNOWN,
    val schemaVersion: Int = DIRECTORY_IDENTITY_SCHEMA_VERSION,
) {
    init {
        require(providerId.isNotBlank())
        require(sourceId.isNotBlank())
        require(volumeId == null || volumeId.isNotBlank())
        require(schemaVersion > 0)
        when (kind) {
            DirectoryIdentityKind.SOURCE_ROOT -> require(providerDirectoryId == null)
            DirectoryIdentityKind.PROVIDER_DIRECTORY ->
                require(!providerDirectoryId.isNullOrBlank())
            DirectoryIdentityKind.LOCATION_ONLY,
            DirectoryIdentityKind.UNKNOWN,
            -> require(providerDirectoryId == null)
        }
    }

    val directoryKey: String?
        get() = when (kind) {
            DirectoryIdentityKind.SOURCE_ROOT,
            DirectoryIdentityKind.PROVIDER_DIRECTORY,
            -> IdentityEncoding.encode(
                "directory-identity-v1",
                listOf(
                    "scope" to kind.name,
                    "provider" to providerId,
                    "source" to sourceId,
                    "volume" to volumeId,
                    "directory" to providerDirectoryId,
                ),
            )
            DirectoryIdentityKind.LOCATION_ONLY,
            DirectoryIdentityKind.UNKNOWN,
            -> null
        }

    val resumeCompatible: Boolean
        get() = directoryKey != null

    companion object {
        fun sourceRoot(
            providerId: String,
            sourceId: String,
            volumeId: String?,
        ): DirectoryIdentity = DirectoryIdentity(
            providerId = providerId,
            sourceId = sourceId,
            volumeId = volumeId,
            kind = DirectoryIdentityKind.SOURCE_ROOT,
        )

        fun providerDirectory(
            providerId: String,
            sourceId: String,
            volumeId: String?,
            providerDirectoryId: String,
        ): DirectoryIdentity = DirectoryIdentity(
            providerId = providerId,
            sourceId = sourceId,
            volumeId = volumeId,
            providerDirectoryId = providerDirectoryId,
            kind = DirectoryIdentityKind.PROVIDER_DIRECTORY,
        )

        fun fromHandle(handle: FileHandle, isSourceRoot: Boolean = false): DirectoryIdentity {
            require(handle.isDirectory)
            return when {
                handle.documentId != null -> providerDirectory(
                    providerId = handle.providerId,
                    sourceId = handle.sourceId,
                    volumeId = handle.volumeId,
                    providerDirectoryId = handle.documentId,
                )
                isSourceRoot -> sourceRoot(handle.providerId, handle.sourceId, handle.volumeId)
                else -> DirectoryIdentity(
                    providerId = handle.providerId,
                    sourceId = handle.sourceId,
                    volumeId = handle.volumeId,
                    kind = DirectoryIdentityKind.LOCATION_ONLY,
                )
            }
        }
    }
}
