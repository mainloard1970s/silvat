package com.nexus.storage.saf

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class SafResumeTokenTest {
    private val sourceId = "source-id"
    private val directoryId = "directory-id"
    private val keyProvider = FakeResumeTokenKeyProvider()
    private val tokens = SafResumeToken(keyProvider)

    @Test
    fun tokenRoundTripsWithoutExposingDocumentIdentity(): Unit = runBlocking {
        val token = tokens.encode(sourceId, directoryId, 42)

        assertFalse(token.contains(directoryId))
        assertFalse(token.contains("content://"))
        assertEquals(42, tokens.decode(token, sourceId, directoryId))
        assertEquals(0, tokens.decode(null, sourceId, directoryId))
    }

    @Test
    fun modifiedFieldsAndInvalidAuthenticationDataAreRejected(): Unit = runBlocking {
        val token = tokens.encode(sourceId, directoryId, 42)
        val parts = token.split('.')
        val modifiedOffset = parts.toMutableList().apply { this[3] = "43" }.joinToString(".")
        val invalidTag = parts.toMutableList().apply {
            this[4] = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32))
        }.joinToString(".")
        val shortTag = parts.toMutableList().apply {
            this[4] = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(31))
        }.joinToString(".")

        assertInvalid { tokens.decode(modifiedOffset, sourceId, directoryId) }
        assertInvalid { tokens.decode(invalidTag, sourceId, directoryId) }
        assertInvalid { tokens.decode(shortTag, sourceId, directoryId) }
    }

    @Test
    fun wrongSourceDirectoryAndIncompatibleVersionsAreRejected(): Unit = runBlocking {
        val token = tokens.encode(sourceId, directoryId, 2)

        assertInvalid { tokens.decode(token, "other-source", directoryId) }
        assertInvalid { tokens.decode(token, sourceId, "other-directory") }
        assertInvalid { tokens.decode(resignWithVersion(token, "1"), sourceId, directoryId) }
        assertInvalid { tokens.decode(resignWithVersion(token, "3"), sourceId, directoryId) }
    }

    @Test
    fun invalidOffsetsAndMalformedTokensAreRejected(): Unit = runBlocking {
        val token = tokens.encode(sourceId, directoryId, 2)

        listOf("-1", "+1", "1.0", "2147483648", "").forEach { offset ->
            assertInvalid { tokens.decode(resignWithOffset(token, offset), sourceId, directoryId) }
        }
        listOf(
            "",
            "not-a-token",
            token + ".extra",
            token.replaceFirst(".", ".."),
            "2.%%%.AAAA.1.AAAA",
            "2.AA=.AA=.1.AAAA",
            "2.${"A".repeat(2000)}.AAAA.1.AAAA",
        ).forEach { malformed ->
            assertInvalid { tokens.decode(malformed, sourceId, directoryId) }
        }
    }

    @Test
    fun keyRotationInvalidatesOldTokensAndKeyFailureFailsClosed(): Unit = runBlocking {
        val oldToken = tokens.encode(sourceId, directoryId, 7)
        keyProvider.secretKey = SecretKeySpec(ByteArray(32) { (255 - it).toByte() }, "HmacSHA256")

        assertInvalid { tokens.decode(oldToken, sourceId, directoryId) }
        val newToken = tokens.encode(sourceId, directoryId, 7)
        assertEquals(7, tokens.decode(newToken, sourceId, directoryId))

        keyProvider.failure = SafResumeTokenKeyException(IllegalStateException("key unavailable"))
        assertEquals(0, tokens.decode(null, sourceId, directoryId))
        assertThrows(SafResumeTokenKeyException::class.java) {
            runBlocking { tokens.encode(sourceId, directoryId, 8) }
        }
        assertThrows(SafResumeTokenKeyException::class.java) {
            runBlocking { tokens.decode(newToken, sourceId, directoryId) }
        }
    }

    @Test
    fun encodedFieldsAreCanonicalAndOffsetsAreBounded(): Unit = runBlocking {
        val token = tokens.encode(sourceId, directoryId, Int.MAX_VALUE)
        val parts = token.split('.')

        assertTrue(parts[4].isNotEmpty())
        assertEquals(
            Int.MAX_VALUE,
            tokens.decode(token, sourceId, directoryId),
        )
        assertInvalid {
            tokens.decode(token.replace(parts[1], parts[1] + "="), sourceId, directoryId)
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
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { block() }
        }
    }
}
