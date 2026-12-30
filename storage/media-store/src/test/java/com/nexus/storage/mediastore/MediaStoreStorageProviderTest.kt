package com.nexus.storage.mediastore

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaStoreStorageProviderTest {
    private val apiLevel = 34
    private val granted = mutableSetOf(
        "android.permission.READ_MEDIA_IMAGES",
        "android.permission.READ_MEDIA_VIDEO",
        "android.permission.READ_MEDIA_AUDIO",
        Manifest.permission.READ_EXTERNAL_STORAGE,
        Manifest.permission.WRITE_EXTERNAL_STORAGE,
    )
    private lateinit var context: Context
    private lateinit var backend: FakeMediaStoreBackend
    private lateinit var provider: MediaStoreStorageProvider
    private var onPermissionCheck: (() -> Unit)? = null

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        backend = FakeMediaStoreBackend(context, apiLevel)
        val permissions = MediaStorePermissionManager(apiLevel) { permission ->
            onPermissionCheck?.invoke()
            if (permission in granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
        }
        provider = MediaStoreStorageProvider(
            backend,
            permissions,
            MediaStoreSourceRegistry(),
            MediaStoreResumeToken(FakeMediaStoreResumeTokenKeyProvider()),
            apiLevel,
        )
    }

    @Test
    fun collectionsRemainSeparateAndHandlesAreProviderScoped() {
        val (images, imagesRoot) = register(MediaStoreCollection.IMAGES)
        val (videos, videosRoot) = register(MediaStoreCollection.VIDEO)
        backend.addItem(Uri.parse(images.uri.value), 1, "image.jpg")
        backend.addItem(
            Uri.parse(videos.uri.value),
            1,
            "video.mp4",
            mimeType = "video/mp4",
        )

        val imageItems = runBlocking { provider.listDirectory(imagesRoot).toList() }
        val videoItems = runBlocking { provider.listDirectory(videosRoot).toList() }

        assertEquals(listOf("image.jpg"), imageItems.single().items.map { it.displayName })
        assertEquals(listOf("video.mp4"), videoItems.single().items.map { it.displayName })
        assertNotEquals(images.sourceId, videos.sourceId)
        assertEquals(MEDIA_STORE_PROVIDER_ID, imageItems.single().items.single().providerId)
        assertEquals("_id ASC", backend.lastSortOrder)
        assertTrue(backend.lastSelection?.contains("is_pending") == true)
    }

    @Test
    fun paginationResumeIsBoundToSourceAndCollection() {
        val (_, root) = register()
        repeat(5) { index -> backend.addItem(Uri.parse(root.uri.value), index + 1L, "file-$index.jpg") }

        val pages = runBlocking { provider.listDirectory(root, pageSize = 2).toList() }
        val resumed = runBlocking {
            provider.listDirectory(root, pageSize = 2, pageToken = pages.first().nextPageToken).toList()
        }
        val (_, otherRoot) = register(MediaStoreCollection.VIDEO)

        assertEquals(3, pages.size)
        assertEquals(listOf("file-2.jpg", "file-3.jpg", "file-4.jpg"), resumed.flatMap { it.items }.map { it.displayName })
        assertThrows(StorageException.InvalidHandle::class.java) {
            runBlocking {
                provider.listDirectory(otherRoot, pageSize = 2, pageToken = pages.first().nextPageToken).toList()
            }
        }
    }

    @Test
    fun largeListingUsesOneQueryAndBoundedPages() {
        val (_, root) = register()
        repeat(120) { index -> backend.addItem(Uri.parse(root.uri.value), index + 1L, "file-%03d.jpg".format(index)) }
        val queriesBefore = backend.queryCount

        val pages = runBlocking { provider.listDirectory(root, pageSize = 17).toList() }

        assertEquals(120, pages.flatMap { it.items }.size)
        assertTrue(pages.all { it.items.size <= 17 })
        assertEquals(queriesBefore + 1, backend.queryCount)
    }

    @Test
    fun pendingWritePublishesAndAppendPreservesContent() {
        val (_, root) = register()
        val file = runBlocking { provider.createFile(root, "new.jpg", "image/jpeg") }
        val uri = Uri.parse(file.uri.value)
        assertEquals(true, backend.pendingOf(uri))

        runBlocking {
            provider.openWrite(file, WriteMode.REPLACE).use { output ->
                output.write("base".toByteArray())
            }
            provider.openWrite(file, WriteMode.APPEND).use { output ->
                output.write("-append".toByteArray())
            }
        }

        assertEquals(false, backend.pendingOf(uri))
        assertEquals("base-append", backend.contentOf(uri))
        assertEquals("base-append", runBlocking { readAll(file) })
    }

    @Test
    fun failedPendingWriteIsCleanedUp() {
        val (_, root) = register()
        val file = runBlocking { provider.createFile(root, "failed.jpg", "image/jpeg") }
        val uri = Uri.parse(file.uri.value)
        backend.writeFailure = IOException("write failed")

        assertThrows(StorageException.WriteFailure::class.java) {
            runBlocking {
                provider.openWrite(file, WriteMode.REPLACE).use { output ->
                    output.write("bad".toByteArray())
                }
            }
        }

        assertFalse(backend.exists(uri))
    }

    @Test
    fun publishFailureAlsoCleansPendingItem() {
        val (_, root) = register()
        val file = runBlocking { provider.createFile(root, "publish-failed.jpg", "image/jpeg") }
        val uri = Uri.parse(file.uri.value)
        backend.updateFailure = IOException("publish failed")

        assertThrows(StorageException.WriteFailure::class.java) {
            runBlocking {
                provider.openWrite(file, WriteMode.REPLACE).use { output ->
                    output.write("content".toByteArray())
                }
            }
        }

        assertFalse(backend.exists(uri))
    }

    @Test
    fun failedCreateVerificationRemovesStillPendingItem() {
        val (_, root) = register()
        backend.queryFailuresRemaining = 1

        assertThrows(StorageException.WriteFailure::class.java) {
            runBlocking { provider.createFile(root, "failed-create.jpg", "image/jpeg") }
        }

        assertEquals(0, backend.itemCount())
    }

    @Test
    fun failedCreateVerificationDoesNotDeletePublishedItem() {
        val (_, root) = register()
        backend.publishInsertedItems = true
        backend.queryFailuresRemaining = 1

        assertThrows(StorageException.WriteFailure::class.java) {
            runBlocking { provider.createFile(root, "published-create.jpg", "image/jpeg") }
        }

        assertEquals(1, backend.itemCount())
    }

    @Test
    fun createVerificationRejectsAutoPublishedItemWithoutDeletingIt() {
        val (_, root) = register()
        backend.publishInsertedItems = true

        assertThrows(StorageException.WriteFailure::class.java) {
            runBlocking { provider.createFile(root, "auto-published.jpg", "image/jpeg") }
        }

        assertEquals(1, backend.itemCount())
    }

    @Test
    fun existingMutationsRequireConsentAndCanProceedAfterApproval() {
        val (_, root) = register()
        val uri = backend.addItem(Uri.parse(root.uri.value), 1, "old.jpg", content = "old".toByteArray())
        val handle = runBlocking { provider.listDirectory(root).toList().single().items.single().handle }
        backend.writeConsentRequired = true

        assertThrows(StorageException.PermissionDenied::class.java) {
            runBlocking { provider.openWrite(handle, WriteMode.REPLACE) }
        }

        backend.writeConsentRequired = false
        runBlocking {
            provider.openWrite(handle, WriteMode.REPLACE).use { output ->
                output.write("new".toByteArray())
            }
        }
        assertEquals("new", backend.contentOf(uri))

        backend.deleteConsentRequired = true
        assertThrows(StorageException.PermissionDenied::class.java) {
            runBlocking { provider.delete(handle) }
        }
        backend.deleteConsentRequired = false
        runBlocking { provider.delete(handle) }
        assertFalse(backend.exists(uri))
    }

    @Test
    fun renameUpdatesMetadataWithoutChangingIdentity() {
        val (_, root) = register()
        backend.addItem(Uri.parse(root.uri.value), 1, "old.jpg")
        val handle = runBlocking { provider.listDirectory(root).toList().single().items.single().handle }

        val renamed = runBlocking { provider.rename(handle, "new.jpg") }

        assertEquals(handle.identityKey, renamed.identityKey)
        assertEquals("new.jpg", runBlocking { provider.queryMetadata(renamed).displayName })
    }

    @Test
    fun unknownPendingStateCannotBeDeleted() {
        val (registration, root) = register()
        val uri = backend.addItem(
            Uri.parse(root.uri.value),
            1,
            "unknown.jpg",
            pending = null,
        )
        val handle = FileHandle(
            sourceId = registration.sourceId,
            uri = StorageUri(uri.toString()),
            providerId = MEDIA_STORE_PROVIDER_ID,
            documentId = "1",
            volumeId = registration.volumeId,
            isDirectory = false,
        )

        assertThrows(StorageException.PermissionDenied::class.java) {
            runBlocking { provider.delete(handle) }
        }

        assertTrue(backend.exists(uri))
    }

    @Test
    fun permissionRevocationStopsListing() {
        val (_, root) = register()
        runBlocking { provider.listDirectory(root).toList() }
        granted.remove("android.permission.READ_MEDIA_IMAGES")

        assertThrows(StorageException.PermissionRevoked::class.java) {
            runBlocking { provider.listDirectory(root).toList() }
        }
    }

    @Test
    fun permissionExpansionDoesNotInvalidatePagination() {
        val (_, root) = register()
        backend.addItem(Uri.parse(root.uri.value), 1, "a.jpg")
        backend.addItem(Uri.parse(root.uri.value), 2, "b.jpg")
        granted.remove("android.permission.READ_MEDIA_IMAGES")
        granted += "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
        var checks = 0
        onPermissionCheck = {
            checks++
            if (checks == 2) granted += "android.permission.READ_MEDIA_IMAGES"
        }

        val pages = runBlocking { provider.listDirectory(root, pageSize = 1).toList() }

        assertEquals(2, pages.size)
    }

    @Test
    fun permissionNarrowingStopsPagination() {
        val (_, root) = register()
        backend.addItem(Uri.parse(root.uri.value), 1, "a.jpg")
        backend.addItem(Uri.parse(root.uri.value), 2, "b.jpg")
        var checks = 0
        onPermissionCheck = {
            checks++
            if (checks == 2) {
                granted.remove("android.permission.READ_MEDIA_IMAGES")
                granted += "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
            }
        }

        assertThrows(StorageException.PermissionRevoked::class.java) {
            runBlocking { provider.listDirectory(root, pageSize = 1).toList() }
        }
    }

    @Test
    fun insertedEntryBeforeOffsetCanDuplicateOnResume() {
        val (_, root) = register()
        backend.addItem(Uri.parse(root.uri.value), 1, "a.jpg")
        backend.addItem(Uri.parse(root.uri.value), 2, "b.jpg")
        backend.addItem(Uri.parse(root.uri.value), 3, "c.jpg")
        val firstPage = runBlocking { provider.listDirectory(root, pageSize = 2).first() }

        backend.addItem(Uri.parse(root.uri.value), 0, "aa.jpg")
        val resumed = runBlocking {
            provider.listDirectory(root, pageSize = 2, pageToken = firstPage.nextPageToken).toList()
        }

        assertEquals(listOf("b.jpg", "c.jpg"), resumed.single().items.map { it.displayName })
    }

    @Test
    fun deletedEntryBeforeOffsetCanSkipOnResume() {
        val (_, root) = register()
        val collectionUri = Uri.parse(root.uri.value)
        backend.addItem(collectionUri, 1, "a.jpg")
        backend.addItem(collectionUri, 2, "b.jpg")
        backend.addItem(collectionUri, 3, "c.jpg")
        backend.addItem(collectionUri, 4, "d.jpg")
        val firstPage = runBlocking { provider.listDirectory(root, pageSize = 2).first() }

        backend.delete(mediaStoreItemUri(collectionUri, 1), null, null)
        val resumed = runBlocking {
            provider.listDirectory(root, pageSize = 2, pageToken = firstPage.nextPageToken).toList()
        }

        assertEquals(listOf("d.jpg"), resumed.single().items.map { it.displayName })
    }

    @Test
    fun renamedEntryIsReevaluatedOnResume() {
        val (_, root) = register()
        val collectionUri = Uri.parse(root.uri.value)
        backend.addItem(collectionUri, 1, "a.jpg")
        backend.addItem(collectionUri, 2, "b.jpg")
        backend.addItem(collectionUri, 3, "c.jpg")
        backend.addItem(collectionUri, 4, "d.jpg")
        val firstPage = runBlocking { provider.listDirectory(root, pageSize = 2).first() }

        backend.update(mediaStoreItemUri(collectionUri, 3), android.content.ContentValues().apply {
            put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, "z.jpg")
        }, null, null)
        val resumed = runBlocking {
            provider.listDirectory(root, pageSize = 2, pageToken = firstPage.nextPageToken).toList()
        }

        assertEquals(listOf("z.jpg", "d.jpg"), resumed.single().items.map { it.displayName })
        assertEquals("3", resumed.single().items.first().handle.documentId)
    }

    private fun register(
        collection: MediaStoreCollection = MediaStoreCollection.IMAGES,
    ): Pair<MediaStoreSourceRegistration, FileHandle> = runBlocking {
        val registration = provider.registerSource(collection, "external_primary")
        registration to provider.rootHandle(registration.sourceId)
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
