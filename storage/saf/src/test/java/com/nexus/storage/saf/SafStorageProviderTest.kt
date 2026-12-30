package com.nexus.storage.saf

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ProviderInfo
import android.net.Uri
import android.provider.DocumentsContract
import com.nexus.core.models.CapabilityState
import com.nexus.core.models.FileHandle
import com.nexus.core.models.StorageUri
import com.nexus.core.storageapi.ProviderOperation
import com.nexus.core.storageapi.StorageException
import com.nexus.core.storageapi.WriteMode
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SafStorageProviderTest {
    private val authority = "com.nexus.test.documents"
    private lateinit var context: Context
    private lateinit var documents: TestDocumentsProvider
    private lateinit var permissions: SafPermissionManager
    private lateinit var provider: SafStorageProvider
    private lateinit var treeUri: Uri

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildContentProvider(TestDocumentsProvider::class.java)
        documents = controller.get()
        controller.create(
            ProviderInfo().apply {
                authority = this@SafStorageProviderTest.authority
                name = TestDocumentsProvider::class.java.name
                packageName = context.packageName
                exported = true
                grantUriPermissions = true
                readPermission = Manifest.permission.MANAGE_DOCUMENTS
                writePermission = Manifest.permission.MANAGE_DOCUMENTS
            },
        )
        permissions = SafPermissionManager(context)
        provider = SafStorageProvider(context, permissions)
        treeUri = DocumentsContract.buildTreeDocumentUri(authority, "root")
    }

    @Test
    fun metadataListingAndPaginationUseDocumentsContract() {
        val root = registerTree()
        documents.addFile("root", "a.txt")
        documents.addFile("root", "b.txt")
        documents.addFile("root", "c.txt")

        val pages = runBlocking { provider.listDirectory(root, pageSize = 2).toList() }

        assertEquals(2, pages.size)
        assertEquals(listOf("a.txt", "b.txt"), pages[0].items.map { it.displayName })
        assertEquals(listOf("c.txt"), pages[1].items.map { it.displayName })
        val resumed = runBlocking {
            provider.listDirectory(root, pageSize = 2, pageToken = pages[0].nextPageToken).toList()
        }
        assertEquals(listOf("c.txt"), resumed.single().items.map { it.displayName })

        val metadata = runBlocking { provider.queryMetadata(pages[0].items.first().handle) }
        assertEquals("a.txt", metadata.displayName)
        assertEquals("text/plain", metadata.mimeType)
        assertEquals(CapabilityState.SUPPORTED, metadata.capabilities.write)
    }

    @Test
    fun replaceAndAppendStreamingRoundTripsThroughParcelFiles() {
        val root = registerTree()
        val file = runBlocking { provider.createFile(root, "stream.txt", "text/plain") }

        runBlocking {
            provider.openWrite(file, WriteMode.REPLACE).use { output ->
                output.write("base".toByteArray())
            }
            provider.openWrite(file, WriteMode.APPEND).use { output ->
                output.write("-append".toByteArray())
            }
            assertEquals("base-append", readAll(file))
        }
        assertEquals("base-append", documents.readContent(file.documentId!!))
    }

    @Test
    fun createRenameDeleteAndEmptyDirectoryWork() {
        val root = registerTree()
        val file = runBlocking { provider.createFile(root, "old.txt", "text/plain") }
        documents.renameReturnsNewId = true

        val renamed = runBlocking { provider.rename(file, "new.txt") }
        assertNotEquals(file.documentId, renamed.documentId)
        assertEquals("new.txt", runBlocking { provider.queryMetadata(renamed).displayName })

        runBlocking { provider.delete(renamed) }
        assertThrows(StorageException.NotFound::class.java) {
            runBlocking { provider.queryMetadata(renamed) }
        }

        val directory = runBlocking { provider.createDirectory(root, "folder") }
        assertTrue(directory.isDirectory)
        val pages = runBlocking { provider.listDirectory(directory).toList() }
        assertTrue(pages.single().items.isEmpty())
    }

    @Test
    fun capabilitiesAndTreeScopeAreEnforced() {
        val root = registerTree()
        documents.addFile("root", "locked.txt", flags = 0)
        val locked = runBlocking { provider.listDirectory(root).toList().single().items.single().handle }

        val unsupported = assertThrows(StorageException.UnsupportedOperation::class.java) {
            runBlocking { provider.openWrite(locked, WriteMode.REPLACE) }
        }
        assertEquals(ProviderOperation.WRITE, unsupported.operation)

        val outsideId = documents.addExternalFile("outside.txt")
        val outside = FileHandle(
            sourceId = root.sourceId,
            uri = StorageUri(DocumentsContract.buildDocumentUriUsingTree(treeUri, outsideId).toString()),
            providerId = "saf",
            documentId = outsideId,
            isDirectory = false,
        )
        assertThrows(StorageException.PermissionDenied::class.java) {
            runBlocking { provider.queryMetadata(outside) }
        }
    }

    @Test
    fun unknownCapabilitiesAreAttemptedRatherThanAssumedUnsupported() {
        val root = registerTree()
        documents.addFile("root", "unknown.txt")
        documents.exposeCapabilityFlags = false
        val handle = runBlocking { provider.listDirectory(root).toList().single().items.single().handle }

        runBlocking {
            provider.openWrite(handle, WriteMode.REPLACE).use { output ->
                output.write("ok".toByteArray())
            }
            assertEquals("ok", readAll(handle))
        }
    }

    @Test
    fun treeHandlesAreCanonicalizedToRegisteredTree() {
        val root = registerTree()
        val fileId = documents.addFile("root", "canonical.txt")
        val plainUri = DocumentsContract.buildDocumentUri(authority, fileId)
        val handle = FileHandle(
            sourceId = root.sourceId,
            uri = StorageUri(plainUri.toString()),
            providerId = "saf",
            documentId = fileId,
            isDirectory = false,
        )

        val metadata = runBlocking { provider.queryMetadata(handle) }

        assertEquals(
            DocumentsContract.buildDocumentUriUsingTree(treeUri, fileId).toString(),
            metadata.handle.uri.value,
        )
    }

    @Test
    fun individualDocumentGrantDoesNotExposeChildren() {
        val fileId = documents.addFile("root", "single.txt")
        val fileUri = DocumentsContract.buildDocumentUri(authority, fileId)
        val fileRegistration = runBlocking {
            permissions.registerDocumentResult(
                Activity.RESULT_OK,
                Intent().setData(fileUri).addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                ),
            )
        }
        val fileHandle = runBlocking { provider.rootHandle(fileRegistration.sourceId) }
        assertEquals("single.txt", runBlocking { provider.queryMetadata(fileHandle).displayName })

        val directoryId = documents.addDirectory("root", "folder")
        val directoryUri = DocumentsContract.buildDocumentUri(authority, directoryId)
        val directoryRegistration = runBlocking {
            permissions.registerDocumentResult(
                Activity.RESULT_OK,
                Intent().setData(directoryUri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            )
        }
        val directoryHandle = runBlocking { provider.rootHandle(directoryRegistration.sourceId) }
        assertThrows(StorageException.PermissionDenied::class.java) {
            runBlocking { provider.listDirectory(directoryHandle).toList() }
        }
    }

    @Test
    fun nullStreamsBecomeTypedFailures() {
        val root = registerTree()
        val file = runBlocking { provider.createFile(root, "null.txt", "text/plain") }
        documents.returnNullStream = true

        assertThrows(StorageException.ReadFailure::class.java) {
            runBlocking { provider.openRead(file) }
        }
        assertThrows(StorageException.WriteFailure::class.java) {
            runBlocking { provider.openWrite(file, WriteMode.REPLACE) }
        }
    }

    private fun registerTree(): FileHandle {
        val result = Intent().setData(treeUri).addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
        val registration = runBlocking { permissions.registerTreeResult(Activity.RESULT_OK, result) }
        return runBlocking { provider.rootHandle(registration.sourceId) }
    }

    private suspend fun readAll(handle: FileHandle): String {
        val result = ByteArrayOutputStream()
        provider.openRead(handle).use { input ->
            val buffer = ByteArray(3)
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                result.write(buffer, 0, count)
            }
        }
        return result.toString("UTF-8")
    }
}
