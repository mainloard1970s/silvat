package com.nexus.storage.mediastore

import android.Manifest
import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaStorePermissionsTest {
    @Test
    fun legacyApiUsesStoragePermissions() {
        val granted = mutableSetOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        val manager = manager(28, granted)

        assertEquals(
            MediaStorePermissionStatus.GRANTED,
            manager.state(MediaStoreCollection.IMAGES, MediaStoreOperation.READ).status,
        )
        assertEquals(
            MediaStorePermissionStatus.DENIED,
            manager.state(MediaStoreCollection.IMAGES, MediaStoreOperation.CREATE).status,
        )

        granted += Manifest.permission.WRITE_EXTERNAL_STORAGE
        assertEquals(
            MediaStorePermissionStatus.GRANTED,
            manager.state(MediaStoreCollection.IMAGES, MediaStoreOperation.CREATE).status,
        )
    }

    @Test
    fun granularPermissionsAreIndependentPerCollection() {
        val manager = manager(33, setOf("android.permission.READ_MEDIA_IMAGES"))

        assertEquals(
            MediaStorePermissionStatus.GRANTED,
            manager.state(MediaStoreCollection.IMAGES, MediaStoreOperation.READ).status,
        )
        assertEquals(
            MediaStorePermissionStatus.DENIED,
            manager.state(MediaStoreCollection.VIDEO, MediaStoreOperation.READ).status,
        )
        assertEquals(
            MediaStorePermissionStatus.DENIED,
            manager.state(MediaStoreCollection.AUDIO, MediaStoreOperation.READ).status,
        )
    }

    @Test
    fun selectedVisualAccessIsRepresentedWithoutGrantingAudio() {
        val manager = manager(34, setOf("android.permission.READ_MEDIA_VISUAL_USER_SELECTED"))

        val images = manager.state(MediaStoreCollection.IMAGES, MediaStoreOperation.READ)
        assertEquals(MediaStorePermissionStatus.SELECTED_ONLY, images.status)
        assertTrue(images.isReadGranted)
        assertEquals(
            MediaStorePermissionStatus.SELECTED_ONLY,
            manager.state(MediaStoreCollection.VIDEO, MediaStoreOperation.READ).status,
        )
        assertEquals(
            MediaStorePermissionStatus.DENIED,
            manager.state(MediaStoreCollection.AUDIO, MediaStoreOperation.READ).status,
        )
    }

    @Test
    fun revokedAccessIsDistinctFromInitialDenial() {
        val granted = mutableSetOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        val manager = manager(32, granted)
        assertEquals(
            MediaStorePermissionStatus.GRANTED,
            manager.state(MediaStoreCollection.IMAGES, MediaStoreOperation.READ).status,
        )

        granted.clear()
        assertEquals(
            MediaStorePermissionStatus.REVOKED,
            manager.state(MediaStoreCollection.IMAGES, MediaStoreOperation.READ).status,
        )
        assertEquals(
            MediaStorePermissionStatus.REVOKED,
            manager.state(MediaStoreCollection.IMAGES, MediaStoreOperation.READ).status,
        )

        granted += Manifest.permission.READ_EXTERNAL_STORAGE
        assertEquals(
            MediaStorePermissionStatus.GRANTED,
            manager.state(MediaStoreCollection.IMAGES, MediaStoreOperation.READ).status,
        )
    }

    @Test
    fun api30MutationRequiresConsentAndDownloadsAreUnsupportedOnApi33() {
        val manager = manager(30, emptySet())
        assertEquals(
            MediaStorePermissionStatus.USER_APPROVAL_REQUIRED,
            manager.state(MediaStoreCollection.IMAGES, MediaStoreOperation.MODIFY).status,
        )

        val api33Manager = manager(33, emptySet())
        assertEquals(
            MediaStorePermissionStatus.UNSUPPORTED,
            api33Manager.state(MediaStoreCollection.DOWNLOADS, MediaStoreOperation.READ).status,
        )
    }

    private fun manager(apiLevel: Int, granted: Set<String>) = MediaStorePermissionManager(apiLevel) { permission ->
        if (permission in granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
    }
}
