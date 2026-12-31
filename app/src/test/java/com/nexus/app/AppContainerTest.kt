package com.nexus.app

import android.content.Context
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppContainerTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(DATABASE_NAME)
    }

    @After
    fun tearDown() {
        context.deleteDatabase(DATABASE_NAME)
    }

    @Test
    fun applicationOwnsOneContainerGraph() {
        val application = RuntimeEnvironment.getApplication() as NexusApplication
        val container = application.container

        assertSame(container, application.container)
        assertSame(container.sourceRepository, container.startupRestoration.repository)
        assertNotNull(container.safRestorer)
        assertNotNull(container.mediaStoreRestorer)
        runBlocking { container.close() }
    }

    @Test
    fun emptyRegistryStartupIsIdempotent() {
        runBlocking {
            val container = AppContainer(context)
            try {
                assertTrue(container.startupRestoration.restore().isEmpty())
                assertTrue(container.startupRestoration.restore().isEmpty())
            } finally {
                container.close()
            }
        }
    }

    @Test
    @Config(sdk = [28])
    fun emptyRegistryStartupSupportsApi28() {
        runBlocking {
            val container = AppContainer(context)
            try {
                assertTrue(container.startupRestoration.restore().isEmpty())
            } finally {
                container.close()
            }
        }
    }

    @Test
    @Config(sdk = [35])
    fun emptyRegistryStartupSupportsApi35() {
        runBlocking {
            val container = AppContainer(context)
            try {
                assertTrue(container.startupRestoration.restore().isEmpty())
            } finally {
                container.close()
            }
        }
    }

    private companion object {
        const val DATABASE_NAME = "nexus-storage.db"
    }
}
