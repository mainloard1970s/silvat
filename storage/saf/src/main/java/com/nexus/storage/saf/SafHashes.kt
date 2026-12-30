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
        "${identity.kind}|${identity.authority}|${identity.documentId}",
    )
}
