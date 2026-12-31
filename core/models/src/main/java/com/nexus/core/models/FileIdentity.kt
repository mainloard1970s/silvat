package com.nexus.core.models

enum class FileIdentityKind {
    PROVIDER_DOCUMENT,
    LOCATION_ONLY,
    UNKNOWN,
}

data class FileIdentity(
    val providerId: String,
    val sourceId: String,
    val volumeId: String? = null,
    val providerDocumentId: String? = null,
    val kind: FileIdentityKind = FileIdentityKind.UNKNOWN,
    val schemaVersion: Int = FILE_IDENTITY_SCHEMA_VERSION,
) {
    init {
        require(providerId.isNotBlank())
        require(sourceId.isNotBlank())
        require(volumeId == null || volumeId.isNotBlank())
        require(schemaVersion > 0)
        when (kind) {
            FileIdentityKind.PROVIDER_DOCUMENT ->
                require(!providerDocumentId.isNullOrBlank())
            FileIdentityKind.LOCATION_ONLY,
            FileIdentityKind.UNKNOWN,
            -> require(providerDocumentId == null)
        }
    }

    val providerIdentityKey: String?
        get() = if (kind == FileIdentityKind.PROVIDER_DOCUMENT) {
            IdentityEncoding.encode(
                "file-identity-v1",
                listOf(
                    "provider" to providerId,
                    "source" to sourceId,
                    "volume" to volumeId,
                    "document" to providerDocumentId,
                ),
            )
        } else {
            null
        }

    companion object {
        fun fromHandle(handle: FileHandle): FileIdentity = if (handle.documentId == null) {
            locationOnly(handle.providerId, handle.sourceId, handle.volumeId)
        } else {
            providerDocument(
                providerId = handle.providerId,
                sourceId = handle.sourceId,
                volumeId = handle.volumeId,
                providerDocumentId = handle.documentId,
            )
        }

        fun providerDocument(
            providerId: String,
            sourceId: String,
            volumeId: String?,
            providerDocumentId: String,
        ): FileIdentity = FileIdentity(
            providerId = providerId,
            sourceId = sourceId,
            volumeId = volumeId,
            providerDocumentId = providerDocumentId,
            kind = FileIdentityKind.PROVIDER_DOCUMENT,
        )

        fun locationOnly(
            providerId: String,
            sourceId: String,
            volumeId: String?,
        ): FileIdentity = FileIdentity(
            providerId = providerId,
            sourceId = sourceId,
            volumeId = volumeId,
            kind = FileIdentityKind.LOCATION_ONLY,
        )

        fun unknown(
            providerId: String,
            sourceId: String,
            volumeId: String?,
        ): FileIdentity = FileIdentity(
            providerId = providerId,
            sourceId = sourceId,
            volumeId = volumeId,
            kind = FileIdentityKind.UNKNOWN,
        )
    }
}
