package com.nexus.storage.saf

import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

internal class FakeResumeTokenKeyProvider(
    var secretKey: SecretKey = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "HmacSHA256"),
) : SafResumeTokenKeyProvider {
    var failure: SafResumeTokenKeyException? = null

    override fun getKey(): SecretKey {
        failure?.let { throw it }
        return secretKey
    }
}
