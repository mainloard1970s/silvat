package com.nexus.storage.saf

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Lazily creates or loads the app-private HMAC key used for SAF resume tokens. Existing entries
 * are never silently replaced; Keystore and key-use failures are surfaced so token validation
 * fails closed instead of falling back to an unauthenticated token.
 */
internal class SafAndroidResumeTokenKeyProvider : SafResumeTokenKeyProvider {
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
                throw SafResumeTokenKeyException(
                    IllegalStateException("Resume token Keystore entry has an unexpected type"),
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
        } catch (error: SafResumeTokenKeyException) {
            throw error
        } catch (error: Exception) {
            throw SafResumeTokenKeyException(error)
        }
    }

    private var keyStore: KeyStore? = null

    private companion object {
        const val ANDROID_KEY_STORE = "AndroidKeyStore"
        const val KEY_ALIAS = "com.nexus.storage.saf.resume-token.v1"
    }
}
