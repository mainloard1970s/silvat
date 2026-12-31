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
import com.nexus.core.storageapi.AccessRequirement
import com.nexus.core.storageapi.ProviderOperation
import com.nexus.core.storageapi.StorageException
import com.nexus.core.storageapi.WriteMode
import com.nexus.core.storageapi.use
import kotlinx.coroutines.flow.first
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
        provider = SafStorageProvider(
            context,
            permissions,
            SafResumeToken(FakeResumeTokenKeyProvider()),
        )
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
        assertNotEquals(file.identityKey, renamed.identityKey)
        assertEquals(
            DocumentsContract.buildDocumentUriUsingTree(treeUri, renamed.documentId!!).toString(),
            renamed.uri.value,
        )
        assertEquals("new.txt", runBlocking { provider.queryMetadata(renamed).displayName })
        assertThrows(StorageException.NotFound::class.java) {
            runBlocking { provider.queryMetadata(file) }
        }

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
    fun largeDirectoryUsesOneCursorAndBoundedPages() {
        val root = registerTree()
        repeat(120) { index ->
            documents.addFile("root", "file-%03d.txt".format(index))
        }

        val pages = runBlocking { provider.listDirectory(root, pageSize = 17).toList() }
        val items = pages.flatMap { it.items }

        assertEquals(120, items.size)
        assertEquals(120, items.map { it.handle.documentId }.distinct().size)
        assertTrue(pages.all { it.items.size <= 17 })
        assertEquals(1, documents.childQueryCount)
    }

    @Test
    fun insertedEntryBeforeOffsetCanDuplicateOnResume() {
        val root = registerTree()
        documents.addFile("root", "a.txt")
        documents.addFile("root", "b.txt")
        documents.addFile("root", "c.txt")
        val firstPage = runBlocking { provider.listDirectory(root, pageSize = 2).first() }

        documents.addFile("root", "aa.txt")
        val resumed = runBlocking {
            provider.listDirectory(root, pageSize = 2, pageToken = firstPage.nextPageToken).toList()
        }

        assertEquals(listOf("b.txt", "c.txt"), resumed.single().items.map { it.displayName })
    }

    @Test
    fun deletedEntryBeforeOffsetCanSkipOnResume() {
        val root = registerTree()
        val ids = listOf("a.txt", "b.txt", "c.txt", "d.txt").map { documents.addFile("root", it) }
        val firstPage = runBlocking { provider.listDirectory(root, pageSize = 2).first() }

        documents.deleteDocument(ids.first())
        val resumed = runBlocking {
            provider.listDirectory(root, pageSize = 2, pageToken = firstPage.nextPageToken).toList()
        }

        assertEquals(listOf("d.txt"), resumed.single().items.map { it.displayName })
    }

    @Test
    fun staleOffsetReturnsAnEmptyPage() {
        val root = registerTree()
        val ids = listOf("a.txt", "b.txt").map { documents.addFile("root", it) }
        val firstPage = runBlocking { provider.listDirectory(root, pageSize = 1).first() }
        ids.forEach { documents.deleteDocument(it) }

        val resumed = runBlocking {
            provider.listDirectory(root, pageSize = 1, pageToken = firstPage.nextPageToken).toList()
        }

        assertTrue(resumed.single().items.isEmpty())
    }

    @Test
    fun renamedEntryIsReevaluatedOnResume() {
        val root = registerTree()
        val ids = listOf("a.txt", "b.txt", "c.txt", "d.txt").map { documents.addFile("root", it) }
        val firstPage = runBlocking { provider.listDirectory(root, pageSize = 2).first() }

        documents.renameDocument(ids[1], "z.txt")
        val resumed = runBlocking {
            provider.listDirectory(root, pageSize = 2, pageToken = firstPage.nextPageToken).toList()
        }

        assertEquals(listOf("d.txt", "z.txt"), resumed.single().items.map { it.displayName })
        assertEquals(ids[1], resumed.single().items[1].handle.documentId)
    }

    @Test
    fun repeatedResumeRequestsRequeryAndReturnCurrentRows() {
        val root = registerTree()
        documents.addFile("root", "a.txt")
        documents.addFile("root", "b.txt")
        documents.addFile("root", "c.txt")
        val firstPage = runBlocking { provider.listDirectory(root, pageSize = 2).first() }
        val queriesBeforeResume = documents.childQueryCount

        val firstResume = runBlocking {
            provider.listDirectory(root, pageSize = 2, pageToken = firstPage.nextPageToken).toList()
        }
        val secondResume = runBlocking {
            provider.listDirectory(root, pageSize = 2, pageToken = firstPage.nextPageToken).toList()
        }

        assertEquals(
            firstResume.map { page -> page.items.map { it.displayName } },
            secondResume.map { page -> page.items.map { it.displayName } },
        )
        assertEquals(queriesBeforeResume + 2, documents.childQueryCount)
    }

    @Test
    fun resumeTokenIsBoundToItsDirectory() {
        val root = registerTree()
        documents.addFile("root", "a.txt")
        documents.addFile("root", "b.txt")
        documents.addFile("root", "c.txt")
        val firstPage = runBlocking { provider.listDirectory(root, pageSize = 2).first() }
        val otherDirectory = runBlocking { provider.createDirectory(root, "other") }

        assertThrows(StorageException.InvalidHandle::class.java) {
            runBlocking {
                provider.listDirectory(
                    otherDirectory,
                    pageSize = 2,
                    pageToken = firstPage.nextPageToken,
                ).toList()
            }
        }
    }

    @Test
    fun individualDocumentRenameChangingIdRequiresReauthorization() {
        val fileId = documents.addFile("root", "single.txt")
        val fileUri = DocumentsContract.buildDocumentUri(authority, fileId)
        val registration = runBlocking {
            permissions.registerDocumentResult(
                Activity.RESULT_OK,
                Intent().setData(fileUri).addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                ),
            )
        }
        val fileHandle = runBlocking { provider.rootHandle(registration.sourceId) }
        documents.renameReturnsNewId = true

        val error = assertThrows(StorageException.PermissionDenied::class.java) {
            runBlocking { provider.rename(fileHandle, "new.txt") }
        }
        val requirement = error.requirement as AccessRequirement.ReauthorizeUri
        assertEquals(
            StorageUri(DocumentsContract.buildDocumentUri(authority, "renamed-$fileId").toString()),
            requirement.uri,
        )
        assertEquals(SafSourceKind.DOCUMENT, permissions.registration(registration.sourceId)?.kind)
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
    @Config(sdk = [28])
    fun nonRootTreeChildRequiresReauthorizationBeforeApi29() {
        runBlocking {
            val root = registerTree()
            documents.addFile("root", "child.txt")
            val child = provider.listDirectory(root).toList().single().items.single().handle

            assertThrows(StorageException.PermissionDenied::class.java) {
                runBlocking { provider.queryMetadata(child) }
            }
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
