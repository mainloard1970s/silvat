package com.nexus.core.models

const val FILE_IDENTITY_SCHEMA_VERSION: Int = 1
const val DIRECTORY_IDENTITY_SCHEMA_VERSION: Int = 1
const val INDEX_SESSION_SCHEMA_VERSION: Int = 1

data class IndexSchemaVersions(
    val identity: Int = FILE_IDENTITY_SCHEMA_VERSION,
    val directory: Int = DIRECTORY_IDENTITY_SCHEMA_VERSION,
    val session: Int = INDEX_SESSION_SCHEMA_VERSION,
) {
    init {
        require(identity > 0)
        require(directory > 0)
        require(session > 0)
    }
}
