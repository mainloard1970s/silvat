package com.nexus.storage.mediastore

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class MediaStoreResumeTokenTest {
    private val sourceId = "source-id"
    private val directoryKey = "collection-v1|images|primary"
    private val keyProvider = FakeMediaStoreResumeTokenKeyProvider()
    private val tokens = MediaStoreResumeToken(keyProvider)

    @Test
    fun tokenRoundTripsWithoutRawDirectoryIdentity(): Unit = runBlocking {
        val token = tokens.encode(sourceId, directoryKey, 42)

        assertFalse(token.contains(directoryKey))
        assertFalse(token.contains("content://"))
        assertEquals(42, tokens.decode(token, sourceId, directoryKey))
        assertEquals(0, tokens.decode(null, sourceId, directoryKey))
    }

    @Test
    fun modifiedWrongBoundAndMalformedTokensAreRejected(): Unit = runBlocking {
        val token = tokens.encode(sourceId, directoryKey, 2)
        val parts = token.split('.')
        val modified = parts.toMutableList().apply { this[3] = "3" }.joinToString(".")
        val invalidTag = parts.toMutableList().apply {
            this[4] = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32))
        }.joinToString(".")

        assertInvalid { tokens.decode(modified, sourceId, directoryKey) }
        assertInvalid { tokens.decode(invalidTag, sourceId, directoryKey) }
        assertInvalid { tokens.decode(token, "other-source", directoryKey) }
        assertInvalid { tokens.decode(token, sourceId, "other-directory") }
        assertInvalid { tokens.decode("not-a-token", sourceId, directoryKey) }
        assertInvalid { tokens.decode(resignWithOffset(token, "-1"), sourceId, directoryKey) }
        assertInvalid { tokens.decode(resignWithOffset(token, "2147483648"), sourceId, directoryKey) }
        assertInvalid { tokens.decode(resignWithVersion(token, "2"), sourceId, directoryKey) }
    }

    @Test
    fun keyRotationAndUnavailabilityFailClosed(): Unit = runBlocking {
        val oldToken = tokens.encode(sourceId, directoryKey, 7)
        keyProvider.secretKey = SecretKeySpec(ByteArray(32) { (255 - it).toByte() }, "HmacSHA256")
        assertInvalid { tokens.decode(oldToken, sourceId, directoryKey) }

        val newToken = tokens.encode(sourceId, directoryKey, 7)
        assertEquals(7, tokens.decode(newToken, sourceId, directoryKey))
        keyProvider.failure = MediaStoreResumeTokenKeyException(IllegalStateException("unavailable"))
        assertEquals(0, tokens.decode(null, sourceId, directoryKey))
        assertThrows(MediaStoreResumeTokenKeyException::class.java) {
            runBlocking { tokens.encode(sourceId, directoryKey, 8) }
        }
    }

    private fun resignWithOffset(token: String, offset: String): String {
        val parts = token.split('.')
        return resign(listOf(parts[0], parts[1], parts[2], offset).joinToString("."))
    }

    private fun resignWithVersion(token: String, version: String): String {
        val parts = token.split('.')
        return resign(listOf(version, parts[1], parts[2], parts[3]).joinToString("."))
    }

    private fun resign(payload: String): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(keyProvider.getKey()) }
        val tag = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(mac.doFinal(payload.toByteArray(Charsets.UTF_8)))
        return "$payload.$tag"
    }

    private fun assertInvalid(block: suspend () -> Unit) {
        assertThrows(IllegalArgumentException::class.java) { runBlocking { block() } }
    }
}
