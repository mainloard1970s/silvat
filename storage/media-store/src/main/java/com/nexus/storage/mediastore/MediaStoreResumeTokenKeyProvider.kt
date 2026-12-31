package com.nexus.storage.mediastore

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** App-private Keystore key for MediaStore resume-token authentication. */
internal class AndroidMediaStoreResumeTokenKeyProvider : MediaStoreResumeTokenKeyProvider {
    @Synchronized
    override fun getKey(): SecretKey {
        try {
            val store = keyStore ?: KeyStore.getInstance(ANDROID_KEY_STORE).also {
                it.load(null)
                keyStore = it
            }
            if (store.containsAlias(KEY_ALIAS)) {
                val existing = store.getKey(KEY_ALIAS, null)
                if (existing is SecretKey) return existing
                throw MediaStoreResumeTokenKeyException(
                    IllegalStateException("MediaStore token Keystore entry has an unexpected type"),
                )
            }
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256)
            generator.init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
                )
                    .setKeySize(256)
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build(),
            )
            return generator.generateKey()
        } catch (error: MediaStoreResumeTokenKeyException) {
            throw error
        } catch (error: Exception) {
            throw MediaStoreResumeTokenKeyException(error)
        }
    }

    private var keyStore: KeyStore? = null

    private companion object {
        const val ANDROID_KEY_STORE = "AndroidKeyStore"
        const val KEY_ALIAS = "com.nexus.storage.mediastore.resume-token.v1"
    }
}
