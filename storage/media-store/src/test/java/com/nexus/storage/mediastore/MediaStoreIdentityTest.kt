package com.nexus.storage.mediastore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class MediaStoreIdentityTest {
    @Test
    fun sourceIdentityScopesCollectionAndVolume() {
        val images = MediaStoreSourceIds.create(MediaStoreCollection.IMAGES, "primary")
        val videos = MediaStoreSourceIds.create(MediaStoreCollection.VIDEO, "primary")
        val secondary = MediaStoreSourceIds.create(MediaStoreCollection.IMAGES, "secondary")
        val legacy = MediaStoreSourceIds.create(MediaStoreCollection.IMAGES, null)

        assertNotEquals(images, videos)
        assertNotEquals(images, secondary)
        assertNotEquals(images, legacy)
        assertEquals(images, MediaStoreSourceIds.create(MediaStoreCollection.IMAGES, "primary"))
    }

    @Test
    fun identityEncodingDoesNotCollideOnNullOrDelimiterValues() {
        assertNotEquals(
            MediaStoreSourceIds.create(MediaStoreCollection.IMAGES, null),
            MediaStoreSourceIds.create(MediaStoreCollection.IMAGES, "null"),
        )
        assertNotEquals(
            MediaStoreSourceIds.create(MediaStoreCollection.IMAGES, "a|value:1:b"),
            MediaStoreSourceIds.create(MediaStoreCollection.IMAGES, "a"),
        )
        assertNotEquals(
            MediaStoreSourceIds.directoryKey(MediaStoreCollection.IMAGES, "one"),
            MediaStoreSourceIds.directoryKey(MediaStoreCollection.VIDEO, "one"),
        )
    }
}
