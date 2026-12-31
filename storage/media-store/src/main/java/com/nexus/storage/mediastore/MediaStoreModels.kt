package com.nexus.storage.mediastore

import android.net.Uri
import com.nexus.core.models.StorageUri

enum class MediaStoreCollection {
    IMAGES,
    VIDEO,
    AUDIO,
    DOWNLOADS,
}

data class MediaStoreSourceRegistration(
    val sourceId: String,
    val collection: MediaStoreCollection,
    val volumeId: String?,
    val uri: StorageUri,
)

internal data class ResolvedMediaStoreSource(
    val registration: MediaStoreSourceRegistration,
    val uri: Uri,
)

internal class MediaStoreSourceRegistry {
    private val sources = mutableMapOf<String, ResolvedMediaStoreSource>()

    @Synchronized
    fun register(source: ResolvedMediaStoreSource): MediaStoreSourceRegistration {
        val existing = sources[source.registration.sourceId]
        if (existing != null) {
            if (existing.registration != source.registration || existing.uri != source.uri) {
                throw IllegalArgumentException("MediaStore source is already registered differently")
            }
            return existing.registration
        }
        sources[source.registration.sourceId] = source
        return source.registration
    }

    @Synchronized
    fun source(sourceId: String): ResolvedMediaStoreSource? = sources[sourceId]

    @Synchronized
    fun remove(sourceId: String) {
        sources.remove(sourceId)
    }

    @Synchronized
    fun sources(): List<MediaStoreSourceRegistration> = sources.values
        .map { it.registration }
        .sortedBy { it.sourceId }
}
