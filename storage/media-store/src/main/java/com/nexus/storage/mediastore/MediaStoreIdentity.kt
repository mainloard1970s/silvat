package com.nexus.storage.mediastore

import java.security.MessageDigest

internal object MediaStoreHashes {
    fun sha256(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte ->
            (byte.toInt() and 0xff).toString(16).padStart(2, '0')
        }
    }
}

internal object MediaStoreSourceIds {
    fun create(collection: MediaStoreCollection, volumeId: String?): String = sha256(
        buildString {
            append("media-store-v2")
            appendField(collection.name)
            appendField(volumeId)
        },
    )

    fun directoryKey(collection: MediaStoreCollection, volumeId: String?): String = buildString {
        append("collection-v1")
        appendField(collection.name)
        appendField(volumeId)
    }

    private fun sha256(value: String): String = MediaStoreHashes.sha256(value)

    private fun StringBuilder.appendField(value: String?) {
        if (value == null) {
            append("|null")
            return
        }
        val bytes = value.toByteArray(Charsets.UTF_8)
        append("|value:")
        append(bytes.size)
        append(':')
        append(value)
    }
}
