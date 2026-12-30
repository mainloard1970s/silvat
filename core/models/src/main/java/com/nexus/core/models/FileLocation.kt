package com.nexus.core.models

enum class FileLocatorKind {
    PROVIDER_DOCUMENT,
    OPAQUE,
    UNRECONSTRUCTIBLE,
}

data class FileLocator(
    val kind: FileLocatorKind,
    val providerDocumentId: String? = null,
    val opaqueValue: String? = null,
) {
    init {
        when (kind) {
            FileLocatorKind.PROVIDER_DOCUMENT -> {
                require(!providerDocumentId.isNullOrBlank())
                require(opaqueValue == null)
            }
            FileLocatorKind.OPAQUE -> {
                require(!opaqueValue.isNullOrBlank())
                require(providerDocumentId == null)
            }
            FileLocatorKind.UNRECONSTRUCTIBLE -> {
                require(providerDocumentId == null)
                require(opaqueValue == null)
            }
        }
    }

    companion object {
        fun providerDocument(documentId: String): FileLocator = FileLocator(
            kind = FileLocatorKind.PROVIDER_DOCUMENT,
            providerDocumentId = documentId,
        )

        fun opaque(value: String): FileLocator = FileLocator(
            kind = FileLocatorKind.OPAQUE,
            opaqueValue = value,
        )

        fun unreconstructible(): FileLocator = FileLocator(
            kind = FileLocatorKind.UNRECONSTRUCTIBLE,
        )
    }
}

data class FileLocation(
    val providerId: String,
    val sourceId: String,
    val volumeId: String?,
    val uri: StorageUri?,
    val locator: FileLocator,
    val observedAtEpochMillis: Long,
) {
    init {
        require(providerId.isNotBlank())
        require(sourceId.isNotBlank())
        require(volumeId == null || volumeId.isNotBlank())
        require(observedAtEpochMillis >= 0)
    }

    val canReconstruct: Boolean
        get() = locator.kind != FileLocatorKind.UNRECONSTRUCTIBLE

    val requiresRevalidation: Boolean
        get() = !canReconstruct

    val locationKey: String?
        get() = when (locator.kind) {
            FileLocatorKind.PROVIDER_DOCUMENT -> IdentityEncoding.encode(
                "file-location-v1",
                listOf(
                    "provider" to providerId,
                    "source" to sourceId,
                    "volume" to volumeId,
                    "locator" to FileLocatorKind.PROVIDER_DOCUMENT.name,
                    "value" to locator.providerDocumentId,
                ),
            )
            FileLocatorKind.OPAQUE -> IdentityEncoding.encode(
                "file-location-v1",
                listOf(
                    "provider" to providerId,
                    "source" to sourceId,
                    "volume" to volumeId,
                    "locator" to FileLocatorKind.OPAQUE.name,
                    "value" to locator.opaqueValue,
                ),
            )
            FileLocatorKind.UNRECONSTRUCTIBLE -> null
        }

    companion object {
        fun fromHandle(handle: FileHandle, observedAtEpochMillis: Long): FileLocation {
            val locator = handle.documentId?.let(FileLocator::providerDocument)
                ?: FileLocator.unreconstructible()
            return FileLocation(
                providerId = handle.providerId,
                sourceId = handle.sourceId,
                volumeId = handle.volumeId,
                uri = handle.uri,
                locator = locator,
                observedAtEpochMillis = observedAtEpochMillis,
            )
        }

        fun restored(
            providerId: String,
            sourceId: String,
            volumeId: String?,
            locator: FileLocator,
            observedAtEpochMillis: Long,
        ): FileLocation = FileLocation(
            providerId = providerId,
            sourceId = sourceId,
            volumeId = volumeId,
            uri = null,
            locator = locator,
            observedAtEpochMillis = observedAtEpochMillis,
        )
    }
}
