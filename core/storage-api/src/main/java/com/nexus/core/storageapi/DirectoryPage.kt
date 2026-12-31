package com.nexus.core.storageapi

import com.nexus.core.models.FileMetadata

/** One page of a directory listing. [nextPageToken] is opaque to callers. */
data class DirectoryPage(
    val items: List<FileMetadata>,
    val nextPageToken: String? = null,
)
