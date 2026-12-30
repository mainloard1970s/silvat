package com.nexus.storage.saf

import android.app.Activity
import android.content.Context
import android.content.Intent
import com.nexus.core.storageapi.AccessRequirement
import com.nexus.core.storageapi.ProviderOperation
import com.nexus.core.storageapi.StorageException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** SAF picker and persistable-grant lifecycle. No permission is persisted from a URI string alone. */
class SafPermissionManager private constructor(
    private val mapper: SafUriMapper,
    private val backend: SafPermissionBackend,
    private val clock: () -> Long,
) {
    constructor(
        context: Context,
        clock: () -> Long = { System.currentTimeMillis() },
    ) : this(
        SafUriMapper(),
        ContentResolverSafPermissionBackend(context.applicationContext, SafUriMapper()),
        clock,
    )

    internal constructor(
        backend: SafPermissionBackend,
        clock: () -> Long = { System.currentTimeMillis() },
    ) : this(SafUriMapper(), backend, clock)

    private val registry = SafSourceRegistry(backend, clock)

    internal val uriMapper: SafUriMapper
        get() = mapper

    fun treePickerIntent(includeWrite: Boolean = true): Intent = pickerIntent(
        Intent.ACTION_OPEN_DOCUMENT_TREE,
        includeWrite,
    )

    fun documentPickerIntent(
        mimeTypes: Array<String>,
        includeWrite: Boolean = false,
    ): Intent {
        require(mimeTypes.isNotEmpty() && mimeTypes.all { it.isNotBlank() }) {
            "At least one non-blank MIME type is required"
        }
        return pickerIntent(Intent.ACTION_OPEN_DOCUMENT, includeWrite).apply {
            type = if (mimeTypes.size == 1) mimeTypes[0] else "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes)
            addCategory(Intent.CATEGORY_OPENABLE)
        }
    }

    suspend fun registerTreeResult(resultCode: Int, data: Intent?): SafSourceRegistration =
        registerResult(resultCode, data, SafSourceKind.TREE)

    suspend fun registerDocumentResult(resultCode: Int, data: Intent?): SafSourceRegistration =
        registerResult(resultCode, data, SafSourceKind.DOCUMENT)

    suspend fun restorePersistedSources(sourceIds: Set<String>? = null): List<SafSourceRegistration> =
        withSafErrors(null, ProviderOperation.QUERY_METADATA) {
            withContext(Dispatchers.IO) { registry.restore(sourceIds) }
        }

    internal suspend fun unregisterSource(sourceId: String) =
        withSafErrors(null, ProviderOperation.DELETE) {
            withContext(Dispatchers.IO) { registry.unregister(sourceId) }
        }

    suspend fun removeSource(sourceId: String) = withSafErrors(null, ProviderOperation.DELETE) {
        withContext(Dispatchers.IO) { registry.remove(sourceId) }
    }

    fun sources(): List<SafSourceRegistration> = registry.sources()

    internal fun registration(sourceId: String): SafSourceRegistration? = registry.registration(sourceId)
    internal fun identity(sourceId: String): SafSourceIdentity? = registry.identity(sourceId)
    internal fun persistedModes(identity: SafSourceIdentity): Set<SafGrantMode>? =
        backend.persistedModes(identity)

    private fun pickerIntent(action: String, includeWrite: Boolean): Intent = Intent(action).apply {
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        if (includeWrite) addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }

    private suspend fun registerResult(
        resultCode: Int,
        data: Intent?,
        expectedKind: SafSourceKind,
    ): SafSourceRegistration = withSafErrors(null, ProviderOperation.CHECK_ACCESSIBILITY) {
        if (resultCode != Activity.RESULT_OK) {
            throw StorageException.PermissionDenied(null, AccessRequirement.GrantPermission)
        }
        val intent = data
            ?: throw StorageException.PermissionDenied(null, AccessRequirement.GrantPermission)
        val uri = intent.data
            ?: throw StorageException.PermissionDenied(null, AccessRequirement.GrantPermission)
        val flags = intent.flags
        val modes = buildSet {
            if (flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0) add(SafGrantMode.READ)
            if (flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0) add(SafGrantMode.WRITE)
        }
        if (modes.isEmpty()) {
            throw StorageException.PermissionDenied(null, AccessRequirement.GrantPermission)
        }
        val persistable = flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0
        withContext(Dispatchers.IO) {
            val identity = mapper.inspectSelected(uri)
            if (identity.kind != expectedKind) {
                throw StorageException.InvalidHandle(null, "Unexpected SAF source kind: ${identity.kind}")
            }
            registry.register(identity, modes, persistable)
        }
    }
}
