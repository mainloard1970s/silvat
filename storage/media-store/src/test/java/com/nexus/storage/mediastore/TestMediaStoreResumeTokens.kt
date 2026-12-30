package com.nexus.storage.mediastore

import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

internal class FakeMediaStoreResumeTokenKeyProvider(
    var secretKey: SecretKey = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "HmacSHA256"),
) : MediaStoreResumeTokenKeyProvider {
    var failure: MediaStoreResumeTokenKeyException? = null

    override fun getKey(): SecretKey {
        failure?.let { throw it }
        return secretKey
    }
}
