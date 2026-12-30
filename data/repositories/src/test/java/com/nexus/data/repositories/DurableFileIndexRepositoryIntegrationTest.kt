package com.nexus.data.repositories

import android.content.Context
import com.nexus.core.models.DirectoryIdentity
import com.nexus.core.models.IndexSessionState
import com.nexus.core.storageapi.FileIndexException
import com.nexus.core.storageapi.StartIndexSessionRequest
import com.nexus.data.database.NexusDatabase
import com.nexus.data.database.SqliteFileIndexStore
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DurableFileIndexRepositoryIntegrationTest {
    private lateinit var context: Context
    private lateinit var database: NexusDatabase
    private lateinit var repository: DurableFileIndexRepository
    private var nextId = 0

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase(TEST_DATABASE)
        database = NexusDatabase(context)
        repository = newRepository()
    }

    @After
    fun tearDown() {
        runBlocking { database.close() }
        context.deleteDatabase(TEST_DATABASE)
    }

    @Test
    fun concurrentStartsHaveExactlyOneActiveSession() = runBlocking {
        val results = coroutineScope {
            List(8) {
                async {
                    runCatching { repository.startSession(request()) }
                }
            }.awaitAll()
        }

        assertEquals(1, results.count { it.isSuccess })
        assertEquals(7, results.count { it.exceptionOrNull() is FileIndexException.ActiveSessionExists })
        val sessions = database.read { db ->
            db.rawQuery("SELECT COUNT(*) FROM index_sessions WHERE state = 'RUNNING'", null).use { cursor ->
                cursor.moveToFirst()
                cursor.getInt(0)
            }
        }
        assertEquals(1, sessions)
    }

    @Test
    fun independentRepositoriesStillEnforceOneActiveSession() = runBlocking {
        val other = DurableFileIndexRepository(
            SqliteFileIndexStore(database, clock = { 1_000L }),
        )
        val results = coroutineScope {
            listOf(
                async { runCatching { repository.startSession(request()) } },
                async { runCatching { other.startSession(request()) } },
            ).awaitAll()
        }

        assertEquals(1, results.count { it.isSuccess })
        assertEquals(
            1,
            results.count { it.exceptionOrNull() is FileIndexException.ActiveSessionExists },
        )
    }

    @Test
    fun repositoryRecreationReadsTheSameSessionHistory() = runBlocking {
        val session = repository.startSession(request())
        database.close()
        database = NexusDatabase(context)
        repository = newRepository()

        val restored = repository.findSession(session.sessionId)!!
        assertEquals(session.sessionId, restored.sessionId)
        assertEquals(session.generation, restored.generation)
        assertEquals(IndexSessionState.RUNNING, restored.state)
        assertEquals(1, database.read { db ->
            db.rawQuery("SELECT COUNT(*) FROM index_sessions", null).use { cursor ->
                cursor.moveToFirst()
                cursor.getInt(0)
            }
        })
    }

    private fun newRepository() = DurableFileIndexRepository(
        SqliteFileIndexStore(
            database,
            clock = { 1_000L },
            idGenerator = { "id-${++nextId}" },
        ),
    )

    private fun request() = StartIndexSessionRequest(
        providerId = "media-store",
        sourceId = "source",
        rootDirectory = DirectoryIdentity.sourceRoot("media-store", "source", "volume"),
    )

    private companion object {
        const val TEST_DATABASE = "nexus-storage.db"
    }
}
