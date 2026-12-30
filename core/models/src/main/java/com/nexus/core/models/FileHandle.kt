package com.nexus.core.models

/**
 * Stable, persistable identity of a file or directory.
 *
 * A URI is not assumed to be globally unique. Identity is therefore scoped by [providerId]
 * and [sourceId], with [documentId] preferred when the provider exposes it. [volumeId] is
 * included in [identityKey] when present so equal URIs on different volumes do not collapse.
 * The versioned identity key uses length-prefixed fields so delimiter characters cannot create
 * ambiguous identities. A document ID keeps identity stable when only the URI changes.
 */
data class FileHandle(
    val sourceId: String,
    val uri: StorageUri,
    val providerId: String,
    val documentId: String? = null,
    val volumeId: String? = null,
    val isDirectory: Boolean,
) {
    init {
        require(sourceId.isNotBlank()) { "sourceId must not be blank" }
        require(providerId.isNotBlank()) { "providerId must not be blank" }
        require(documentId == null || documentId.isNotBlank()) { "documentId must be null or non-blank" }
        require(volumeId == null || volumeId.isNotBlank()) { "volumeId must be null or non-blank" }
    }

    val identityKey: String
        get() = buildString {
            append("v2")
            appendIdentityField("provider", providerId)
            appendIdentityField("source", sourceId)
            volumeId?.let { appendIdentityField("volume", it) }
            if (documentId != null) {
                appendIdentityField("document", documentId)
            } else {
                appendIdentityField("uri", uri.value)
            }
        }
}

private fun StringBuilder.appendIdentityField(label: String, value: String) {
    append('|')
    append(label)
    append(':')
    append(value.toByteArray(Charsets.UTF_8).size)
    append(':')
    append(value)
}
