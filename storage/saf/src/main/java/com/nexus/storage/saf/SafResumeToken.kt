package com.nexus.storage.saf

import java.util.Base64

/** Opaque, validated resume tokens containing no raw document URI or document ID. */
internal object SafResumeToken {
    private const val VERSION = "1"

    fun encode(sourceId: String, directoryId: String, offset: Int): String {
        require(offset >= 0) { "offset must be non-negative" }
        val payload = listOf(
            VERSION,
            encodeField(sourceId),
            encodeField(SafHashes.sha256(directoryId)),
            offset.toString(),
        ).joinToString(".")
        return "$payload.${SafHashes.sha256(payload).take(16)}"
    }

    fun decode(token: String?, expectedSourceId: String, expectedDirectoryId: String): Int {
        if (token == null) return 0
        val parts = token.split('.')
        require(parts.size == 5 && parts[0] == VERSION) { "Invalid resume token version" }
        val payload = parts.take(4).joinToString(".")
        require(parts[4] == SafHashes.sha256(payload).take(16)) { "Invalid resume token checksum" }
        require(decodeField(parts[1]) == expectedSourceId) { "Resume token source mismatch" }
        require(decodeField(parts[2]) == SafHashes.sha256(expectedDirectoryId)) {
            "Resume token directory mismatch"
        }
        val offset = parts[3].toIntOrNull() ?: throw IllegalArgumentException("Invalid resume offset")
        require(offset >= 0) { "Invalid resume offset" }
        return offset
    }

    private fun encodeField(value: String): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(value.toByteArray(Charsets.UTF_8))

    private fun decodeField(value: String): String = String(
        Base64.getUrlDecoder().decode(value),
        Charsets.UTF_8,
    )
}
