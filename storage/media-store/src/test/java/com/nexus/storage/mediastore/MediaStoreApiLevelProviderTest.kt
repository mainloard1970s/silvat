package com.nexus.storage.mediastore

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import com.nexus.core.storageapi.WriteMode
import com.nexus.core.storageapi.use
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class MediaStoreApiLevelProviderTest {
    @Test
    @Config(sdk = [28])
    fun api28UsesLegacyCollectionAndDirectWrites() = runBlocking {
        val granted = mutableSetOf(
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.WRITE_EXTERNAL_STORAGE,
        )
        val fixture = fixture(28, granted)
        val registration = fixture.provider.registerSource(MediaStoreCollection.IMAGES)
        val root = fixture.provider.rootHandle(registration.sourceId)

        assertNull(registration.volumeId)
        val file = fixture.provider.createFile(root, "legacy.jpg", "image/jpeg")
        fixture.provider.openWrite(file, WriteMode.REPLACE).use { output ->
            output.write("legacy".toByteArray())
        }

        assertNull(fixture.backend.pendingOf(Uri.parse(file.uri.value)))
        assertEquals("legacy", fixture.backend.contentOf(Uri.parse(file.uri.value)))
    }

    @Test
    @Config(sdk = [29])
    fun api29UsesPendingItemsAndLegacyMutationAuthorization() = runBlocking {
        val granted = mutableSetOf(
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.WRITE_EXTERNAL_STORAGE,
        )
        val fixture = fixture(29, granted)
        fixture.backend.writeConsentRequired = true
        val registration = fixture.provider.registerSource(
            MediaStoreCollection.IMAGES,
            "external_primary",
        )
        val root = fixture.provider.rootHandle(registration.sourceId)
        val file = fixture.provider.createFile(root, "pending.jpg", "image/jpeg")
        val uri = Uri.parse(file.uri.value)

        assertTrue(fixture.backend.pendingOf(uri) == true)
        fixture.provider.openWrite(file, WriteMode.REPLACE).use { output ->
            output.write("published".toByteArray())
        }
        assertEquals(false, fixture.backend.pendingOf(uri))

        fixture.provider.openWrite(file, WriteMode.APPEND).use { output ->
            output.write("-append".toByteArray())
        }
        assertEquals("published-append", fixture.backend.contentOf(uri))
    }

    private fun fixture(apiLevel: Int, granted: Set<String>): Fixture {
        val context: Context = RuntimeEnvironment.getApplication()
        val backend = FakeMediaStoreBackend(context, apiLevel)
        val permissions = MediaStorePermissionManager(apiLevel) { permission ->
            if (permission in granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
        }
        val provider = MediaStoreStorageProvider(
            backend,
            permissions,
            MediaStoreSourceRegistry(),
            MediaStoreResumeToken(FakeMediaStoreResumeTokenKeyProvider()),
            apiLevel,
        )
        return Fixture(backend, provider)
    }

    private data class Fixture(
        val backend: FakeMediaStoreBackend,
        val provider: MediaStoreStorageProvider,
    )
}
