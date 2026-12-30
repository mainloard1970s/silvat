package com.nexus.storage.saf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class SafResumeTokenTest {
    @Test
    fun tokenRoundTripsWithoutExposingDirectoryId() {
        val token = SafResumeToken.encode("source-id", "secret-document-id", 42)

        assertFalse(token.contains("secret-document-id"))
        assertEquals(42, SafResumeToken.decode(token, "source-id", "secret-document-id"))
        assertEquals(0, SafResumeToken.decode(null, "source-id", "secret-document-id"))
    }

    @Test
    fun malformedMismatchedAndTamperedTokensAreRejected() {
        val token = SafResumeToken.encode("source-id", "directory-id", 2)

        assertThrows(IllegalArgumentException::class.java) {
            SafResumeToken.decode("not-a-token", "source-id", "directory-id")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SafResumeToken.decode(token, "other-source", "directory-id")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SafResumeToken.decode(token, "source-id", "other-directory")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SafResumeToken.decode(token.dropLast(1) + "x", "source-id", "directory-id")
        }
    }
}
