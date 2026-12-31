package com.nexus.core.storageapi

import com.nexus.core.models.StorageSourceDescriptor

interface StorageSourceDescriptorStore {
    suspend fun find(providerId: String, sourceId: String): StorageSourceDescriptor?

    suspend fun findAll(providerId: String? = null): List<StorageSourceDescriptor>

    suspend fun upsert(descriptor: StorageSourceDescriptor)

    suspend fun replaceAll(descriptors: List<StorageSourceDescriptor>)

    suspend fun delete(providerId: String, sourceId: String): Boolean
}

interface StorageSourceRestorer {
    val providerId: String

    suspend fun register(descriptor: StorageSourceDescriptor): StorageSourceDescriptor

    suspend fun restore(descriptors: List<StorageSourceDescriptor>): List<StorageSourceDescriptor>

    suspend fun refreshAccess(descriptor: StorageSourceDescriptor): StorageSourceDescriptor

    suspend fun setEnabled(descriptor: StorageSourceDescriptor, enabled: Boolean): StorageSourceDescriptor

    suspend fun remove(descriptor: StorageSourceDescriptor)
}

interface StorageSourceRepository {
    suspend fun register(descriptor: StorageSourceDescriptor): StorageSourceDescriptor

    suspend fun restore(): List<StorageSourceDescriptor>

    suspend fun sources(providerId: String? = null): List<StorageSourceDescriptor>

    suspend fun refreshAccess(providerId: String, sourceId: String): StorageSourceDescriptor

    suspend fun setEnabled(providerId: String, sourceId: String, enabled: Boolean): StorageSourceDescriptor

    suspend fun remove(providerId: String, sourceId: String)
}
