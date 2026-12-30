package com.nexus.storage.mediastore

import android.content.Context
import android.content.pm.PackageManager
import com.nexus.core.models.StorageSourceAccessState
import com.nexus.core.models.StorageSourceDescriptor
import com.nexus.core.models.StorageSourceKind
import com.nexus.core.storageapi.StorageException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaStoreStorageSourceRestorerTest {
    private val apiLevel = 34
    private val granted = mutableSetOf("android.permission.READ_MEDIA_IMAGES")
    private val volumes = mutableSetOf("external_primary", "secondary")
    private lateinit var context: Context
    private lateinit var backend: FakeMediaStoreBackend
    private lateinit var provider: MediaStoreStorageProvider
    private lateinit var restorer: MediaStoreStorageSourceRestorer

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        backend = FakeMediaStoreBackend(context, apiLevel, volumes)
        provider = newProvider()
        restorer = MediaStoreStorageSourceRestorer(provider, { 2_000L })
    }

    @Test
    fun sourceIsRestoredAfterProviderRecreation() = runBlocking {
        val descriptor = descriptor()
        restorer.register(descriptor)
        val recreatedProvider = newProvider()
        val recreatedRestorer = MediaStoreStorageSourceRestorer(recreatedProvider, { 2_000L })

        val restored = recreatedRestorer.restore(listOf(descriptor)).single()

        assertEquals(StorageSourceAccessState.ACCESSIBLE, restored.lastAccessState)
        assertEquals(
            setOf(descriptor.sourceId),
            recreatedProvider.sources().map { it.sourceId }.toSet(),
        )
    }

    @Test
    fun permissionChangeWhileStoppedIsReflected() = runBlocking {
        val descriptor = descriptor()
        restorer.register(descriptor)
        granted.remove("android.permission.READ_MEDIA_IMAGES")
        val recreatedProvider = newProvider(permissions = permissions)
        val recreatedRestorer = MediaStoreStorageSourceRestorer(recreatedProvider, { 2_000L })

        val restored = recreatedRestorer.restore(listOf(descriptor)).single()

        assertEquals(StorageSourceAccessState.PERMISSION_REVOKED, restored.lastAccessState)
        assertEquals("external_primary", restored.volumeId)
    }

    @Test
    fun missingVolumeIsTemporaryAndDoesNotDeleteDescriptor() = runBlocking {
        val descriptor = descriptor()
        restorer.register(descriptor)
        volumes.remove("external_primary")
        val recreatedProvider = newProvider()
        val recreatedRestorer = MediaStoreStorageSourceRestorer(recreatedProvider, { 2_000L })

        val restored = recreatedRestorer.restore(listOf(descriptor)).single()

        assertEquals(StorageSourceAccessState.TEMPORARILY_UNAVAILABLE, restored.lastAccessState)
        assertEquals("external_primary", restored.volumeId)
        assertTrue(recreatedProvider.sources().isEmpty())
    }

    @Test
    fun volumeReappearanceRestoresAccess() = runBlocking {
        val descriptor = descriptor()
        restorer.register(descriptor)
        volumes.remove("external_primary")
        val unavailableProvider = newProvider()
        val unavailableRestorer = MediaStoreStorageSourceRestorer(unavailableProvider, { 2_000L })
        assertEquals(
            StorageSourceAccessState.TEMPORARILY_UNAVAILABLE,
            unavailableRestorer.restore(listOf(descriptor)).single().lastAccessState,
        )

        volumes += "external_primary"
        val reappearedProvider = newProvider()
        val reappearedRestorer = MediaStoreStorageSourceRestorer(reappearedProvider, { 2_000L })
        val restored = reappearedRestorer.restore(listOf(descriptor)).single()

        assertEquals(StorageSourceAccessState.ACCESSIBLE, restored.lastAccessState)
        assertEquals(1, reappearedProvider.sources().size)
    }

    @Test
    fun disableAndRemoveOnlyUnregisterSource() = runBlocking {
        val descriptor = descriptor()
        restorer.register(descriptor)

        restorer.setEnabled(descriptor, false)
        assertTrue(provider.sources().isEmpty())

        restorer.setEnabled(descriptor, true)
        assertEquals(1, provider.sources().size)

        restorer.remove(descriptor)
        assertTrue(provider.sources().isEmpty())
    }

    @Test
    fun selectedVisualAccessChangesAreRevalidated() = runBlocking {
        val descriptor = descriptor()
        restorer.register(descriptor)
        granted.remove("android.permission.READ_MEDIA_IMAGES")
        granted += "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
        val recreatedProvider = newProvider(permissions = permissions)
        val recreatedRestorer = MediaStoreStorageSourceRestorer(recreatedProvider, { 2_000L })

        val selected = recreatedRestorer.restore(listOf(descriptor)).single()

        assertEquals(StorageSourceAccessState.ACCESSIBLE, selected.lastAccessState)
        assertEquals(
            MediaStorePermissionStatus.SELECTED_ONLY,
            recreatedProvider.permissionState(
                MediaStoreCollection.IMAGES,
                MediaStoreOperation.READ,
            ).status,
        )

        granted.remove("android.permission.READ_MEDIA_VISUAL_USER_SELECTED")
        val revoked = recreatedRestorer.restore(listOf(descriptor)).single()
        assertEquals(StorageSourceAccessState.PERMISSION_REVOKED, revoked.lastAccessState)
    }

    @Test
    fun mismatchedSourceIdentityIsRejected() {
        assertThrows(StorageException.InvalidHandle::class.java) {
            runBlocking { restorer.refreshAccess(descriptor().copy(sourceId = "other")) }
        }
    }

    @Test
    fun invalidCollectionIsRejected() {
        assertThrows(StorageException.InvalidHandle::class.java) {
            runBlocking { restorer.register(descriptor().copy(category = "UNKNOWN")) }
        }
    }

    private lateinit var permissions: MediaStorePermissionManager

    private fun newProvider(
        permissions: MediaStorePermissionManager = MediaStorePermissionManager(apiLevel) { permission ->
            if (permission in granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
        },
    ): MediaStoreStorageProvider {
        this.permissions = permissions
        return MediaStoreStorageProvider(
            backend,
            permissions,
            MediaStoreSourceRegistry(),
            MediaStoreResumeToken(FakeMediaStoreResumeTokenKeyProvider()),
            apiLevel,
        )
    }

    private fun descriptor() = StorageSourceDescriptor(
        sourceId = MediaStoreSourceIds.create(MediaStoreCollection.IMAGES, "external_primary"),
        providerId = MEDIA_STORE_PROVIDER_ID,
        kind = StorageSourceKind.COLLECTION,
        category = MediaStoreCollection.IMAGES.name,
        volumeId = "external_primary",
        registeredAtEpochMillis = 100L,
        lastAccessState = StorageSourceAccessState.UNKNOWN,
    )
}
