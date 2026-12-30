package com.nexus.core.storageapi

/** Explicit destination semantics for a streaming write. */
enum class WriteMode {
    /** Replace or truncate the destination; this may overwrite existing content. */
    REPLACE,

    /** Append to the destination without replacing existing content. */
    APPEND,
}
