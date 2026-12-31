package com.nexus.core.models

internal object IdentityEncoding {
    fun encode(version: String, fields: List<Pair<String, String?>>): String = buildString {
        append(version)
        fields.forEach { (label, value) ->
            append('|')
            append(label)
            append(':')
            if (value == null) {
                append("null")
            } else {
                val bytes = value.toByteArray(Charsets.UTF_8)
                append("value:")
                append(bytes.size)
                append(':')
                append(value)
            }
        }
    }
}
