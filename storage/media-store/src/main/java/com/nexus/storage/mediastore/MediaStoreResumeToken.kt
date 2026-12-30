package com.nexus.storage.mediastore

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.SecretKey

internal fun interface MediaStoreResumeTokenKeyProvider {
    fun getKey(): SecretKey
}

internal class MediaStoreResumeTokenKeyException(cause: Throwable) :
    RuntimeException("MediaStore resume token key is unavailable or invalid", cause)

/** Versioned HMAC-SHA-256 resume state with no raw media URI or numeric media ID. */
internal class MediaStoreResumeToken(
    private val keyProvider: MediaStoreResumeTokenKeyProvider,
) {
    suspend fun encode(sourceId: String, directoryKey: String, offset: Int): String {
        require(sourceId.isNotBlank()) { "Source ID must not be blank" }
        require(directoryKey.isNotBlank()) { "Directory key must not be blank" }
        require(offset >= 0) { "offset must be non-negative" }
        return withContext(Dispatchers.IO) {
            val payload = listOf(
                VERSION,
                encodeField(sourceId),
                encodeField(MediaStoreHashes.sha256(directoryKey)),
                offset.toString(),
            ).joinToString(".")
            "$payload.${encodeBytes(authenticationTag(payload))}"
        }
    }

    suspend fun decode(token: String?, expectedSourceId: String, expectedDirectoryKey: String): Int {
        if (token == null) return 0
        require(expectedSourceId.isNotBlank()) { "Source ID must not be blank" }
        require(expectedDirectoryKey.isNotBlank()) { "Directory key must not be blank" }
        return withContext(Dispatchers.IO) {
            decodeToken(token, expectedSourceId, expectedDirectoryKey)
        }
    }

    private fun decodeToken(token: String, expectedSourceId: String, expectedDirectoryKey: String): Int {
        require(token.length <= MAX_TOKEN_LENGTH) { "Invalid MediaStore resume token length" }
        val parts = token.split('.')
        require(parts.size == 5) { "Invalid MediaStore resume token structure" }
        require(parts[0] == VERSION) { "Incompatible MediaStore resume token version" }
        val sourceId = decodeField(parts[1])
        require(sourceId.isNotBlank()) { "Invalid MediaStore resume token source" }
        val directoryHash = decodeField(parts[2])
        require(DIRECTORY_HASH.matches(directoryHash)) { "Invalid MediaStore resume token directory" }
        val offset = parseOffset(parts[3])
        val suppliedTag = decodeBytes(parts[4])
        require(suppliedTag.size == TAG_SIZE_BYTES) {
            "Invalid MediaStore resume token authentication data"
        }

        val payload = parts.take(4).joinToString(".")
        val expectedTag = authenticationTag(payload)
        require(MessageDigest.isEqual(expectedTag, suppliedTag)) {
            "Invalid MediaStore resume token authentication"
        }
        require(sourceId == expectedSourceId) { "MediaStore resume token source mismatch" }
        require(
            MessageDigest.isEqual(
                directoryHash.toByteArray(Charsets.UTF_8),
                MediaStoreHashes.sha256(expectedDirectoryKey).toByteArray(Charsets.UTF_8),
            )
        ) { "MediaStore resume token directory mismatch" }
        return offset
    }

    private fun parseOffset(value: String): Int {
        require(value.isNotEmpty() && value.all { it in '0'..'9' }) { "Invalid MediaStore resume offset" }
        val offset = value.toLongOrNull()
            ?: throw IllegalArgumentException("Invalid MediaStore resume offset")
        require(offset in 0..Int.MAX_VALUE.toLong()) { "Invalid MediaStore resume offset" }
        return offset.toInt()
    }

    private fun authenticationTag(payload: String): ByteArray = try {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(keyProvider.getKey())
        mac.doFinal(payload.toByteArray(Charsets.UTF_8))
    } catch (error: MediaStoreResumeTokenKeyException) {
        throw error
    } catch (error: GeneralSecurityException) {
        throw MediaStoreResumeTokenKeyException(error)
    } catch (error: RuntimeException) {
        throw MediaStoreResumeTokenKeyException(error)
    }

    private fun encodeField(value: String): String = encodeBytes(value.toByteArray(Charsets.UTF_8))
    private fun decodeField(value: String): String = String(decodeBytes(value), Charsets.UTF_8)

    private fun encodeBytes(value: ByteArray): String = Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(value)

    private fun decodeBytes(value: String): ByteArray {
        require(value.isNotEmpty()) { "Invalid MediaStore resume token encoding" }
        val decoded = try {
            Base64.getUrlDecoder().decode(value)
        } catch (error: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid MediaStore resume token encoding", error)
        }
        require(encodeBytes(decoded) == value) { "Invalid MediaStore resume token encoding" }
        return decoded
    }

    private companion object {
        const val VERSION = "1"
        const val HMAC_ALGORITHM = "HmacSHA256"
        const val MAX_TOKEN_LENGTH = 1024
        const val TAG_SIZE_BYTES = 32
        val DIRECTORY_HASH = Regex("[0-9a-f]{64}")
    }
}
