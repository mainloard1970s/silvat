package com.nexus.core.storageapi.fake

import com.nexus.core.models.CapabilityState
import com.nexus.core.models.FileCapabilities
import com.nexus.core.models.FileHandle
import com.nexus.core.models.FileMetadata
import com.nexus.core.models.StorageUri
import com.nexus.core.storageapi.AccessRequirement
import com.nexus.core.storageapi.DirectoryPage
import com.nexus.core.storageapi.ProviderOperation
import com.nexus.core.storageapi.StorageException
import com.nexus.core.storageapi.StorageInputStream
import com.nexus.core.storageapi.StorageOutputStream
import com.nexus.core.storageapi.StorageProvider
import com.nexus.core.storageapi.WriteMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.io.ByteArrayOutputStream

/**
 * Test-only in-memory provider. It is intentionally not thread-safe and is not suitable for
 * large files. Unlike the production contract, a successfully closed fake output stream commits
 * its buffered content atomically; failed or cancelled writes are never committed.
 */
class InMemoryStorageProvider(
    override val providerId: String = DEFAULT_PROVIDER_ID,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : StorageProvider {
    override var supportedOperations: Set<ProviderOperation> = ProviderOperation.entries.toSet()

    var openReadDelayMillis: Long = 0
    var readDelayMillis: Long = 0
    var writeDelayMillis: Long = 0

    private var unavailable = false
    private var nextId = 1
    private val nodes = mutableMapOf<String, Node>()
    private val denied = mutableMapOf<String, AccessRequirement?>()
    private val revoked = mutableMapOf<String, AccessRequirement?>()
    private val writeFailures = mutableMapOf<String, StorageException>()

    val rootHandle: FileHandle

    init {
        val root = Node(
            id = "root",
            handle = FileHandle(
                sourceId = SOURCE_ID,
                uri = StorageUri("fake://$SOURCE_ID/root"),
                providerId = providerId,
                documentId = "root",
                volumeId = VOLUME_ID,
                isDirectory = true,
            ),
            parentId = null,
            displayName = null,
            mimeType = null,
            sizeBytes = null,
            lastModifiedEpochMillis = null,
            createdEpochMillis = null,
            capabilities = FileCapabilities(),
            content = null,
        )
        nodes[root.id] = root
        rootHandle = root.handle
    }

    override suspend fun queryMetadata(handle: FileHandle): FileMetadata {
        requireOperation(ProviderOperation.QUERY_METADATA, handle)
        val node = requireNode(handle)
        checkAccess(node)
        return node.toMetadata()
    }

    override fun listDirectory(
        directory: FileHandle,
        pageSize: Int,
        pageToken: String?,
    ): Flow<DirectoryPage> {
        require(pageSize > 0) { "pageSize must be positive" }
        return flow {
            requireOperation(ProviderOperation.LIST_DIRECTORY, directory)
            val node = requireNode(directory)
            checkAccess(node)
            if (!node.handle.isDirectory) {
                throw StorageException.InvalidHandle(directory, "Expected a directory")
            }
            val children = nodes.values
                .filter { it.parentId == node.id }
                .sortedBy { it.displayName ?: it.id }
            val index = when {
                pageToken == null -> 0
                else -> pageToken.toIntOrNull()
                    ?: throw StorageException.InvalidHandle(directory, "Invalid page token")
            }
            if (index !in 0..children.size) {
                throw StorageException.InvalidHandle(directory, "Invalid page token")
            }
            if (children.isEmpty() || index == children.size) {
                emit(DirectoryPage(emptyList()))
                return@flow
            }
            var current = index
            while (current < children.size) {
                val end = minOf(current + pageSize, children.size)
                val nextToken = if (end < children.size) end.toString() else null
                emit(DirectoryPage(children.subList(current, end).map { it.toMetadata() }, nextToken))
                current = end
            }
        }
    }

    override suspend fun openRead(handle: FileHandle): StorageInputStream {
        requireOperation(ProviderOperation.READ, handle)
        val node = requireNode(handle)
        checkAccess(node)
        requireFileCapability(node, ProviderOperation.READ)
        if (node.handle.isDirectory) {
            throw StorageException.InvalidHandle(handle, "Cannot open a directory for reading")
        }
        if (openReadDelayMillis > 0) delay(openReadDelayMillis)
        return FakeStorageInputStream(node.handle, node.content?.copyOf() ?: ByteArray(0))
    }

    override suspend fun openWrite(handle: FileHandle, mode: WriteMode): StorageOutputStream {
        requireOperation(ProviderOperation.WRITE, handle)
        val node = requireNode(handle)
        checkAccess(node)
        requireFileCapability(node, ProviderOperation.WRITE)
        if (node.handle.isDirectory) {
            throw StorageException.InvalidHandle(handle, "Cannot open a directory for writing")
        }
        return FakeStorageOutputStream(node, mode)
    }

    override suspend fun createFile(
        parent: FileHandle,
        displayName: String,
        mimeType: String?,
    ): FileHandle {
        requireOperation(ProviderOperation.CREATE_FILE, parent)
        require(displayName.isNotBlank()) { "displayName must not be blank" }
        val parentNode = requireNode(parent)
        checkAccess(parentNode)
        if (!parentNode.handle.isDirectory) {
            throw StorageException.InvalidHandle(parent, "Parent is not a directory")
        }
        ensureNameAvailable(parentNode, displayName)
        val node = newNode(parentNode, displayName, mimeType, isDirectory = false)
        nodes[node.id] = node
        return node.handle
    }

    override suspend fun createDirectory(parent: FileHandle, displayName: String): FileHandle {
        requireOperation(ProviderOperation.CREATE_DIRECTORY, parent)
        require(displayName.isNotBlank()) { "displayName must not be blank" }
        val parentNode = requireNode(parent)
        checkAccess(parentNode)
        if (!parentNode.handle.isDirectory) {
            throw StorageException.InvalidHandle(parent, "Parent is not a directory")
        }
        ensureNameAvailable(parentNode, displayName)
        val node = newNode(parentNode, displayName, mimeType = null, isDirectory = true)
        nodes[node.id] = node
        return node.handle
    }

    override suspend fun rename(handle: FileHandle, newDisplayName: String): FileHandle {
        requireOperation(ProviderOperation.RENAME, handle)
        require(newDisplayName.isNotBlank()) { "newDisplayName must not be blank" }
        val node = requireNode(handle)
        checkAccess(node)
        requireFileCapability(node, ProviderOperation.RENAME)
        val duplicate = nodes.values.firstOrNull {
            it.parentId == node.parentId && it.id != node.id && it.displayName == newDisplayName
        }
        if (duplicate != null) throw StorageException.AlreadyExists(duplicate.handle)
        node.displayName = newDisplayName
        return node.handle
    }

    override suspend fun delete(handle: FileHandle) {
        requireOperation(ProviderOperation.DELETE, handle)
        val node = requireNode(handle)
        checkAccess(node)
        requireFileCapability(node, ProviderOperation.DELETE)
        if (node.handle.isDirectory && nodes.values.any { it.parentId == node.id }) {
            throw StorageException.WriteFailure(node.handle, IllegalStateException("Directory is not empty"))
        }
        nodes.remove(node.id)
        denied.remove(node.id)
        revoked.remove(node.id)
        writeFailures.remove(node.id)
    }

    override suspend fun checkAccessibility(handle: FileHandle) {
        requireOperation(ProviderOperation.CHECK_ACCESSIBILITY, handle)
        val node = requireNode(handle)
        checkAccess(node)
    }

    fun updateMetadata(handle: FileHandle, update: (FileMetadata) -> FileMetadata) {
        val node = requireNode(handle)
        val updated = update(node.toMetadata())
        node.displayName = updated.displayName
        node.mimeType = updated.mimeType
        node.sizeBytes = updated.sizeBytes
        node.lastModifiedEpochMillis = updated.lastModifiedEpochMillis
        node.createdEpochMillis = updated.createdEpochMillis
        node.capabilities = updated.capabilities
    }

    fun contentOf(handle: FileHandle): ByteArray {
        val node = requireNode(handle)
        return node.content?.copyOf()
            ?: throw StorageException.InvalidHandle(handle, "Not a file")
    }

    fun denyPermission(handle: FileHandle, requirement: AccessRequirement? = null) {
        denied[requireNode(handle).id] = requirement
    }

    fun revokePermission(handle: FileHandle, requirement: AccessRequirement? = null) {
        revoked[requireNode(handle).id] = requirement
    }

    fun clearAccessFailures(handle: FileHandle) {
        val id = requireNode(handle).id
        denied.remove(id)
        revoked.remove(id)
    }

    fun failWrites(handle: FileHandle, cause: Throwable) {
        val node = requireNode(handle)
        writeFailures[node.id] = StorageException.WriteFailure(node.handle, cause)
    }

    fun clearWriteFailures(handle: FileHandle) {
        writeFailures.remove(requireNode(handle).id)
    }

    fun setUnavailable(value: Boolean) {
        unavailable = value
    }

    private fun newNode(
        parent: Node,
        displayName: String,
        mimeType: String?,
        isDirectory: Boolean,
    ): Node {
        val id = "doc-${nextId++}"
        val now = clock()
        return Node(
            id = id,
            handle = FileHandle(
                sourceId = SOURCE_ID,
                uri = StorageUri("fake://$SOURCE_ID/$id"),
                providerId = providerId,
                documentId = id,
                volumeId = parent.handle.volumeId,
                isDirectory = isDirectory,
            ),
            parentId = parent.id,
            displayName = displayName,
            mimeType = mimeType,
            sizeBytes = if (isDirectory) null else 0L,
            lastModifiedEpochMillis = if (isDirectory) null else now,
            createdEpochMillis = if (isDirectory) null else now,
            capabilities = FileCapabilities(),
            content = if (isDirectory) null else ByteArray(0),
        )
    }

    private fun ensureNameAvailable(parent: Node, displayName: String) {
        val existing = nodes.values.firstOrNull {
            it.parentId == parent.id && it.displayName == displayName
        }
        if (existing != null) throw StorageException.AlreadyExists(existing.handle)
    }

    private fun requireNode(handle: FileHandle): Node {
        ensureProviderAvailable()
        if (handle.providerId != providerId || handle.sourceId != SOURCE_ID) {
            throw StorageException.InvalidHandle(handle, "Handle belongs to another provider/source")
        }
        val id = handle.documentId
            ?: throw StorageException.InvalidHandle(handle, "Fake provider requires documentId")
        return nodes[id] ?: throw StorageException.NotFound(handle)
    }

    private fun requireOperation(operation: ProviderOperation, handle: FileHandle) {
        if (operation !in supportedOperations) {
            throw StorageException.UnsupportedOperation(operation, handle)
        }
    }

    private fun requireFileCapability(node: Node, operation: ProviderOperation) {
        val state = when (operation) {
            ProviderOperation.READ -> node.capabilities.read
            ProviderOperation.WRITE -> node.capabilities.write
            ProviderOperation.RENAME -> node.capabilities.rename
            ProviderOperation.DELETE -> node.capabilities.delete
            else -> return
        }
        when (state) {
            CapabilityState.UNSUPPORTED ->
                throw StorageException.UnsupportedOperation(operation, node.handle)
            CapabilityState.TEMPORARILY_UNAVAILABLE ->
                throw StorageException.ProviderUnavailable(providerId, node.handle)
            CapabilityState.SUPPORTED, CapabilityState.UNKNOWN -> Unit
        }
    }

    private fun checkAccess(node: Node) {
        if (revoked.containsKey(node.id)) {
            throw StorageException.PermissionRevoked(node.handle, revoked[node.id])
        }
        if (denied.containsKey(node.id)) {
            throw StorageException.PermissionDenied(node.handle, denied[node.id])
        }
    }

    private fun ensureProviderAvailable() {
        if (unavailable) throw StorageException.ProviderUnavailable(providerId)
    }

    private fun Node.toMetadata(): FileMetadata = FileMetadata(
        handle = handle,
        displayName = displayName,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        lastModifiedEpochMillis = lastModifiedEpochMillis,
        createdEpochMillis = createdEpochMillis,
        capabilities = capabilities,
    )

    private inner class FakeStorageInputStream(
        private val handle: FileHandle,
        private val content: ByteArray,
    ) : StorageInputStream {
        private var position = 0
        private var closed = false

        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            requireRegion(buffer, offset, length)
            checkOpen()
            if (length == 0) return 0
            if (readDelayMillis > 0) delay(readDelayMillis)
            if (position >= content.size) return -1
            val count = minOf(length, content.size - position)
            content.copyInto(
                destination = buffer,
                destinationOffset = offset,
                startIndex = position,
                endIndex = position + count,
            )
            position += count
            return count
        }

        override suspend fun close() {
            closed = true
        }

        private fun checkOpen() {
            if (closed) throw StorageException.InvalidHandle(handle, "Input stream is closed")
        }
    }

    private inner class FakeStorageOutputStream(
        private val node: Node,
        mode: WriteMode,
    ) : StorageOutputStream {
        private val buffer = ByteArrayOutputStream().apply {
            if (mode == WriteMode.APPEND) node.content?.let { write(it) }
        }
        private var closed = false
        private var failed = false

        override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
            requireRegion(buffer, offset, length)
            checkOpen()
            try {
                if (writeDelayMillis > 0) delay(writeDelayMillis)
                writeFailures[node.id]?.let { throw it }
                this.buffer.write(buffer, offset, length)
            } catch (throwable: Throwable) {
                failed = true
                throw throwable
            }
        }

        override suspend fun flush() {
            checkOpen()
            try {
                writeFailures[node.id]?.let { throw it }
            } catch (throwable: Throwable) {
                failed = true
                throw throwable
            }
        }

        override suspend fun close() {
            if (closed) return
            if (!failed) {
                val bytes = buffer.toByteArray()
                node.content = bytes
                if (node.sizeBytes != null) node.sizeBytes = bytes.size.toLong()
                if (node.lastModifiedEpochMillis != null) node.lastModifiedEpochMillis = clock()
            }
            closed = true
        }

        private fun checkOpen() {
            if (closed) throw StorageException.InvalidHandle(node.handle, "Output stream is closed")
        }
    }

    private data class Node(
        val id: String,
        val handle: FileHandle,
        val parentId: String?,
        var displayName: String?,
        var mimeType: String?,
        var sizeBytes: Long?,
        var lastModifiedEpochMillis: Long?,
        var createdEpochMillis: Long?,
        var capabilities: FileCapabilities,
        var content: ByteArray?,
    )

    private companion object {
        const val DEFAULT_PROVIDER_ID = "fake"
        const val SOURCE_ID = "memory"
        const val VOLUME_ID = "volume-1"

        fun requireRegion(buffer: ByteArray, offset: Int, length: Int) {
            require(offset >= 0 && length >= 0 && offset <= buffer.size - length) {
                "Invalid buffer region"
            }
        }
    }
}
