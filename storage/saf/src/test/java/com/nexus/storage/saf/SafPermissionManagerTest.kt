package com.nexus.storage.saf

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.provider.DocumentsContract
import com.nexus.core.storageapi.StorageException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CancellationException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SafPermissionManagerTest {
    private val authority = "com.nexus.test.documents"
    private lateinit var context: Context
    private lateinit var manager: SafPermissionManager

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        manager = SafPermissionManager(context)
    }

    @Test
    fun pickerIntentsUseSafActionsAndActualGrantFlags() {
        val tree = manager.treePickerIntent()
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, tree.action)
        assertTrue(tree.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertTrue(tree.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0)
        assertTrue(tree.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0)

        val document = manager.documentPickerIntent(arrayOf("text/plain", "image/*"))
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, document.action)
        assertEquals("*/*", document.type)
        assertEquals(
            listOf("text/plain", "image/*"),
            document.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.toList(),
        )
        assertFalse(document.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0)
    }

    @Test
    fun nonPersistableResultIsRegisteredWithoutPersistence() {
        val uri = DocumentsContract.buildDocumentUri(authority, "file")
        val result = Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

        val registration = runBlocking { manager.registerDocumentResult(Activity.RESULT_OK, result) }

        assertFalse(registration.persisted)
        assertEquals(setOf(SafGrantMode.READ), registration.grantedModes)
        assertTrue(context.contentResolver.persistedUriPermissions.isEmpty())
    }

    @Test
    fun cancelledWrongKindAndMissingGrantsAreRejected() {
        val documentUri = DocumentsContract.buildDocumentUri(authority, "file")
        val wrongKind = Intent().setData(documentUri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertThrows(StorageException.InvalidHandle::class.java) {
            runBlocking { manager.registerTreeResult(Activity.RESULT_OK, wrongKind) }
        }
        assertThrows(StorageException.PermissionDenied::class.java) {
            runBlocking { manager.registerDocumentResult(Activity.RESULT_CANCELED, wrongKind) }
        }
        val noModes = Intent().setData(documentUri)
        assertThrows(StorageException.PermissionDenied::class.java) {
            runBlocking { manager.registerDocumentResult(Activity.RESULT_OK, noModes) }
        }
    }

    @Test
    fun cancellationIsNotWrapped() {
        val cancellation = CancellationException("stop")
        val thrown = assertThrows(CancellationException::class.java) {
            runBlocking {
                withSafErrors(null, com.nexus.core.storageapi.ProviderOperation.READ) {
                    throw cancellation
                }
            }
        }
        assertSame(cancellation, thrown)
    }
}
