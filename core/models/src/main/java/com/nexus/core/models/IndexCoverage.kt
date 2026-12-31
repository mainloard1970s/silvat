package com.nexus.core.models

enum class CoverageAccessScope {
    FULL,
    SELECTED,
    SINGLE_DOCUMENT,
    TREE_SUBTREE,
    UNKNOWN,
}

enum class UnvisitedAreaState {
    UNKNOWN,
    NOT_REQUESTED,
    PERMISSION_LIMITED,
    TEMPORARILY_UNAVAILABLE,
    NOT_INDEXED,
}

data class IndexCoverage(
    val providerId: String,
    val sourceId: String,
    val accessScope: CoverageAccessScope,
    val sourceRegistered: Boolean,
    val sourceAccessible: Boolean,
    val partiallyAccessible: Boolean,
    val directoriesDiscovered: Int,
    val directoriesEnumerated: Int,
    val directoriesInaccessible: Int,
    val itemsObserved: Int,
    val uniqueItemsIndexed: Int,
    val itemsWithIncompleteMetadata: Int,
    val unvisitedDirectoryCount: Int,
    val temporarilyUnavailable: Boolean,
    val unvisitedAreaState: UnvisitedAreaState,
    val scopedEnumerationComplete: Boolean,
    val scanAccessState: StorageSourceAccessState? = null,
    val descriptorAccessState: StorageSourceAccessState? = null,
    val currentAccessState: StorageSourceAccessState? = null,
    val liveAuthorizationVerified: Boolean = false,
) {
    init {
        require(directoriesDiscovered >= 0)
        require(directoriesEnumerated >= 0)
        require(directoriesInaccessible >= 0)
        require(itemsObserved >= 0)
        require(uniqueItemsIndexed >= 0)
        require(itemsWithIncompleteMetadata >= 0)
        require(unvisitedDirectoryCount >= 0)
        require(directoriesEnumerated <= directoriesDiscovered)
    }
}
