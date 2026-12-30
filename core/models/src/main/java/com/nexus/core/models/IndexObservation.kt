package com.nexus.core.models

data class IndexObservation(
    val observationId: String,
    val identity: FileIdentity,
    val location: FileLocation,
    val parentDirectory: DirectoryIdentity,
    val metadata: IndexItemMetadata,
    val rowIndex: Int,
    val observedAtEpochMillis: Long,
) {
    init {
        require(observationId.isNotBlank())
        require(rowIndex >= 0)
        require(observedAtEpochMillis >= 0)
        require(location.providerId == identity.providerId)
        require(location.sourceId == identity.sourceId)
        require(location.volumeId == identity.volumeId)
        require(parentDirectory.providerId == identity.providerId)
        require(parentDirectory.sourceId == identity.sourceId)
        require(parentDirectory.volumeId == identity.volumeId)
    }
}
