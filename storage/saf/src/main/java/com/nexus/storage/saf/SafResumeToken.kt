package com.nexus.storage.saf

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.SecretKey

internal fun interface SafResumeTokenKeyProvider {
    fun getKey(): SecretKey
}

internal class SafResumeTokenKeyException(cause: Throwable) :
    RuntimeException("Resume token key is unavailable or invalid", cause)

/**
 * Versioned, HMAC-SHA-256 authenticated resume state. Tokens are not encrypted and contain no
 * raw document URI or document ID.
 */
internal class SafResumeToken(
    private val keyProvider: SafResumeTokenKeyProvider,
) {
    suspend fun encode(sourceId: String, directoryId: String, offset: Int): String {
        require(sourceId.isNotBlank()) { "Source ID must not be blank" }
        require(directoryId.isNotBlank()) { "Directory ID must not be blank" }
        require(offset >= 0) { "offset must be non-negative" }
        return withContext(Dispatchers.IO) {
            val payload = listOf(
                VERSION,
                encodeField(sourceId),
                encodeField(SafHashes.sha256(directoryId)),
                offset.toString(),
            ).joinToString(".")
            "$payload.${encodeBytes(authenticationTag(payload))}"
        }
    }

    suspend fun decode(token: String?, expectedSourceId: String, expectedDirectoryId: String): Int {
        if (token == null) return 0
        require(expectedSourceId.isNotBlank()) { "Source ID must not be blank" }
        require(expectedDirectoryId.isNotBlank()) { "Directory ID must not be blank" }
        return withContext(Dispatchers.IO) { decodeToken(token, expectedSourceId, expectedDirectoryId) }
    }

    private fun decodeToken(token: String, expectedSourceId: String, expectedDirectoryId: String): Int {
        require(token.length <= MAX_TOKEN_LENGTH) { "Invalid resume token length" }
        val parts = token.split('.')
        require(parts.size == 5) { "Invalid resume token structure" }
        require(parts[0] == VERSION) { "Incompatible resume token version" }

        val sourceId = decodeField(parts[1])
        require(sourceId.isNotBlank()) { "Invalid resume token source" }
        val directoryHash = decodeField(parts[2])
        require(DIRECTORY_HASH.matches(directoryHash)) { "Invalid resume token directory" }
        val offset = parseOffset(parts[3])
        val suppliedTag = decodeBytes(parts[4])
        require(suppliedTag.size == TAG_SIZE_BYTES) { "Invalid resume token authentication data" }

        val payload = parts.take(4).joinToString(".")
        val expectedTag = authenticationTag(payload)
        require(MessageDigest.isEqual(expectedTag, suppliedTag)) {
            "Invalid resume token authentication"
        }
        require(sourceId == expectedSourceId) { "Resume token source mismatch" }
        require(
            MessageDigest.isEqual(
                directoryHash.toByteArray(Charsets.UTF_8),
                SafHashes.sha256(expectedDirectoryId).toByteArray(Charsets.UTF_8),
            )
        ) { "Resume token directory mismatch" }
        return offset
    }

    private fun parseOffset(value: String): Int {
        require(value.isNotEmpty() && value.all { it in '0'..'9' }) { "Invalid resume offset" }
        val offset = value.toLongOrNull() ?: throw IllegalArgumentException("Invalid resume offset")
        require(offset in 0..Int.MAX_VALUE.toLong()) { "Invalid resume offset" }
        return offset.toInt()
    }

    private fun authenticationTag(payload: String): ByteArray = try {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(keyProvider.getKey())
        mac.doFinal(payload.toByteArray(Charsets.UTF_8))
    } catch (error: SafResumeTokenKeyException) {
        throw error
    } catch (error: GeneralSecurityException) {
        throw SafResumeTokenKeyException(error)
    } catch (error: RuntimeException) {
        throw SafResumeTokenKeyException(error)
    }

    private fun encodeField(value: String): String = encodeBytes(value.toByteArray(Charsets.UTF_8))

    private fun decodeField(value: String): String = String(decodeBytes(value), Charsets.UTF_8)

    private fun encodeBytes(value: ByteArray): String = Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(value)

    private fun decodeBytes(value: String): ByteArray {
        require(value.isNotEmpty()) { "Invalid resume token encoding" }
        val decoded = try {
            Base64.getUrlDecoder().decode(value)
        } catch (error: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid resume token encoding", error)
        }
        require(encodeBytes(decoded) == value) { "Invalid resume token encoding" }
        return decoded
    }

    private companion object {
        const val VERSION = "2"
        const val HMAC_ALGORITHM = "HmacSHA256"
        const val MAX_TOKEN_LENGTH = 1024
        const val TAG_SIZE_BYTES = 32
        val DIRECTORY_HASH = Regex("[0-9a-f]{64}")
    }
}
