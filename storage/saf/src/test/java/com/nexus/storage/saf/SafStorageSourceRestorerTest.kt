package com.nexus.storage.saf

import android.Manifest
import android.content.Context
import android.content.pm.ProviderInfo
import android.provider.DocumentsContract
import com.nexus.core.models.StorageSourceAccessState
import com.nexus.core.models.StorageSourceDescriptor
import com.nexus.core.models.StorageSourceKind
import com.nexus.core.models.StorageUri
import com.nexus.core.storageapi.StorageException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SafStorageSourceRestorerTest {
    private val authority = "com.nexus.test.documents"
    private lateinit var context: Context
    private lateinit var documents: TestDocumentsProvider
    private lateinit var backend: FakeBackend
    private lateinit var permissions: SafPermissionManager
    private lateinit var provider: SafStorageProvider
    private lateinit var restorer: SafStorageSourceRestorer
    private lateinit var treeIdentity: SafSourceIdentity

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildContentProvider(TestDocumentsProvider::class.java)
        documents = controller.get()
        controller.create(
            ProviderInfo().apply {
                this.authority = this@SafStorageSourceRestorerTest.authority
                name = TestDocumentsProvider::class.java.name
                packageName = context.packageName
                exported = true
                grantUriPermissions = true
                readPermission = Manifest.permission.MANAGE_DOCUMENTS
                writePermission = Manifest.permission.MANAGE_DOCUMENTS
            },
        )
        documents.addFile("root", "a.txt")
        backend = FakeBackend()
        permissions = SafPermissionManager(backend, { 1_000L })
        provider = SafStorageProvider(
            context,
            permissions,
            SafResumeToken(FakeResumeTokenKeyProvider()),
        )
        restorer = SafStorageSourceRestorer(permissions, provider, { 2_000L })
        val treeUri = DocumentsContract.buildTreeDocumentUri(authority, "root")
        treeIdentity = SafSourceIdentity(
            kind = SafSourceKind.TREE,
            authority = authority,
            documentId = "root",
            selectedUri = StorageUri(treeUri.toString()),
            rootUri = StorageUri(
                DocumentsContract.buildDocumentUriUsingTree(treeUri, "root").toString(),
            ),
        )
    }

    @Test
    fun availableTreeGrantIsRestoredAndRevalidated() = runBlocking {
        backend.persistedGrants = listOf(
            SafPersistedGrant(treeIdentity, setOf(SafGrantMode.READ), 100L),
        )

        val restored = restorer.restore(listOf(descriptor(treeIdentity))).single()

        assertEquals(StorageSourceAccessState.ACCESSIBLE, restored.lastAccessState)
        assertEquals(StorageSourceKind.TREE, restored.kind)
        assertEquals(2_000L, restored.lastSuccessfulAccessCheckEpochMillis)
        assertEquals(1, permissions.sources().size)
    }

    @Test
    fun missingGrantIsRevokedWithoutReleasingAnything() = runBlocking {
        val restored = restorer.restore(listOf(descriptor(treeIdentity))).single()

        assertEquals(StorageSourceAccessState.PERMISSION_REVOKED, restored.lastAccessState)
        assertTrue(permissions.sources().isEmpty())
        assertTrue(backend.released.isEmpty())
    }

    @Test
    fun grantCanBeRestoredAfterRevocationAndReauthorization() = runBlocking {
        val descriptor = descriptor(treeIdentity)
        backend.persistedGrants = listOf(
            SafPersistedGrant(treeIdentity, setOf(SafGrantMode.READ), 100L),
        )
        assertEquals(
            StorageSourceAccessState.ACCESSIBLE,
            restorer.restore(listOf(descriptor)).single().lastAccessState,
        )

        backend.persistedGrants = emptyList()
        assertEquals(
            StorageSourceAccessState.PERMISSION_REVOKED,
            restorer.restore(listOf(descriptor)).single().lastAccessState,
        )

        backend.persistedGrants = listOf(
            SafPersistedGrant(treeIdentity, setOf(SafGrantMode.READ), 200L),
        )
        val reauthorized = restorer.restore(listOf(descriptor)).single()
        assertEquals(StorageSourceAccessState.ACCESSIBLE, reauthorized.lastAccessState)
        assertEquals(1, permissions.sources().size)
    }

    @Test
    fun individualDocumentGrantRemainsDocument() = runBlocking {
        val documentId = documents.addFile("root", "single.txt")
        val documentUri = DocumentsContract.buildDocumentUri(authority, documentId)
        val identity = SafSourceIdentity(
            kind = SafSourceKind.DOCUMENT,
            authority = authority,
            documentId = documentId,
            selectedUri = StorageUri(documentUri.toString()),
            rootUri = StorageUri(documentUri.toString()),
        )
        backend.persistedGrants = listOf(SafPersistedGrant(identity, setOf(SafGrantMode.READ)))

        val restored = restorer.restore(listOf(descriptor(identity))).single()

        assertEquals(StorageSourceKind.DOCUMENT, restored.kind)
        assertEquals(StorageSourceAccessState.ACCESSIBLE, restored.lastAccessState)
    }

    @Test
    fun disableDoesNotReleaseButExplicitRemoveDoes() = runBlocking {
        backend.persistedGrants = listOf(SafPersistedGrant(treeIdentity, setOf(SafGrantMode.READ)))
        val descriptor = descriptor(treeIdentity)
        restorer.restore(listOf(descriptor))

        restorer.setEnabled(descriptor, false)

        assertTrue(backend.released.isEmpty())
        assertTrue(permissions.sources().isEmpty())

        restorer.remove(descriptor.copy(enabled = false))

        assertEquals(1, backend.released.size)
        assertEquals(treeIdentity to setOf(SafGrantMode.READ), backend.released.single())
    }

    @Test
    fun registrationRequiresActualPersistedGrant() {
        assertThrows(StorageException.PermissionDenied::class.java) {
            runBlocking { restorer.register(descriptor(treeIdentity)) }
        }
    }

    private fun descriptor(identity: SafSourceIdentity) = StorageSourceDescriptor(
        sourceId = SafSourceIds.create(identity),
        providerId = SAF_PROVIDER_ID,
        kind = when (identity.kind) {
            SafSourceKind.TREE -> StorageSourceKind.TREE
            SafSourceKind.DOCUMENT -> StorageSourceKind.DOCUMENT
        },
        category = identity.authority,
        registeredAtEpochMillis = 100L,
        lastAccessState = StorageSourceAccessState.UNKNOWN,
    )

    private class FakeBackend : SafPermissionBackend {
        val released = mutableListOf<Pair<SafSourceIdentity, Set<SafGrantMode>>>()
        var persistedGrants = listOf<SafPersistedGrant>()

        override fun take(identity: SafSourceIdentity, modes: Set<SafGrantMode>) {
            persistedGrants = persistedGrants.filterNot { it.identity == identity } +
                SafPersistedGrant(identity, modes, 1_000L)
        }

        override fun release(identity: SafSourceIdentity, modes: Set<SafGrantMode>) {
            released += identity to modes
            persistedGrants = persistedGrants.filterNot { it.identity == identity }
        }

        override fun persistedModes(identity: SafSourceIdentity): Set<SafGrantMode>? =
            persistedGrants.filter { it.identity == identity }
                .flatMap { it.grantedModes }
                .toSet()
                .ifEmpty { null }

        override fun persisted(): List<SafPersistedGrant> = persistedGrants
    }
}
