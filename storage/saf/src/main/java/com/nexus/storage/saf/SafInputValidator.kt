package com.nexus.storage.saf

internal object SafInputValidator {
    private const val DEFAULT_BINARY_MIME_TYPE = "application/octet-stream"

    fun displayName(value: String): String {
        require(value.isNotBlank() && value.length <= 255) { "Invalid display name length" }
        require(value.none { it == '/' || it == '\\' || it == '\u0000' }) { "Invalid display name characters" }
        return value
    }

    fun mimeType(value: String?): String {
        val result = value ?: DEFAULT_BINARY_MIME_TYPE
        require(result.isNotBlank() && result.none { it.isISOControl() }) { "Invalid MIME type" }
        return result
    }
}
