package com.nexus.storage.saf

import java.security.MessageDigest

internal object SafHashes {
    fun sha256(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte ->
            (byte.toInt() and 0xff).toString(16).padStart(2, '0')
        }
    }
}

internal object SafSourceIds {
    fun create(identity: SafSourceIdentity): String = SafHashes.sha256(
        buildString {
            append("v2")
            appendField(identity.kind.name)
            appendField(identity.authority)
            appendField(identity.documentId)
        },
    )

    private fun StringBuilder.appendField(value: String) {
        append('|')
        append(value.toByteArray(Charsets.UTF_8).size)
        append(':')
        append(value)
    }
}
