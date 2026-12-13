package com.aharou.feature.workspace.domain

import android.app.Application
import android.content.ContentResolver
import android.content.Context
import android.content.UriPermission
import android.database.MatrixCursor
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class SafTreeFileAccessTest {
    private val root = Environment.getExternalStorageDirectory().absolutePath + "/Sample"
    private val uri = DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents", "primary:Sample")
    private val resolver = mockk<ContentResolver>()
    private val context = mockk<Context> { every { contentResolver } returns resolver }
    private val permission = mockk<UriPermission> {
        every { this@mockk.uri } returns this@SafTreeFileAccessTest.uri
        every { isReadPermission } returns true
        every { isWritePermission } returns true
    }

    @Test fun failedCommitRestoresOriginalWithoutCleanup() {
        val files = mutableMapOf("saved.bak" to "original")
        val failure = java.io.IOException("rename failed")
        val result = runCatching {
            commitTreeReplacement("demo", "saved.bak", replace = { throw failure },
                restore = { files["demo"] = files.remove("saved.bak")!! },
                cleanup = { fail("must not clean up on failure") })
        }
        assertSame(failure, result.exceptionOrNull())
        assertEquals(mapOf("demo" to "original"), files)
    }

    @Test fun failedRollbackIdentifiesSurvivingBackup() {
        val files = mutableMapOf("saved.bak" to "original")
        val failure = runCatching {
            commitTreeReplacement("demo", "saved.bak", replace = { error("commit") },
                restore = { error("restore") }, cleanup = { files.clear() })
        }.exceptionOrNull()
        assertTrue(failure is java.io.IOException)
        assertTrue(failure?.message.orEmpty().contains("saved.bak"))
        assertEquals("original", files["saved.bak"])
    }

    @Test fun successfulCommitOnlyCleansUpAfterReplacement() {
        val steps = mutableListOf<String>()
        commitTreeReplacement("demo", "saved.bak", replace = { steps.add("replace") },
            restore = { steps.add("restore") }, cleanup = { steps.add("cleanup") })
        assertEquals(listOf("replace", "cleanup"), steps)
    }

    @Test fun aliasesResolveWithinTheGrantedRootOnly() {
        for (prefix in listOf("~/workspace/", "/root/workspace/", "/home/user/workspace/", "$root/", "")) {
            assertEquals("dir/name", treeRelativePath(prefix + "dir/./name", root, "/home/user"))
        }
        assertNull(treeRelativePath("${root}Other/file", root, "/root"))
        assertNull(treeRelativePath("~/.aharou/settings", root, "/root"))
        for (bad in listOf("../other", "~/workspace/dir/../../x", "a\\b", "a\u0000b")) {
            assertTrue(runCatching { treeRelativePath(bad, root, "/root") }.isFailure)
        }
    }

    @Test fun documentIdsAndRecursiveDestinationsRespectBoundaries() {
        assertEquals("primary:Sample", childDocumentId("primary:", "Sample"))
        assertEquals("1234-ABCD:Sample/file", childDocumentId("1234-ABCD:Sample", "file"))
        assertTrue(runCatching { childDocumentId("primary:Sample", "../other") }.isFailure)
        requireSeparateTrees("one", "one-more/file")
        for (other in listOf("", "one", "one/file", "ONE/file")) {
            assertTrue(runCatching { requireSeparateTrees("one", other) }.isFailure)
        }
    }

    @Test fun lostGrantOrUnlinkedRecordNeverQueriesOrFallsBack() {
        var registered = true
        val access = SafTreeFileAccess(context, root, uri, "/root") { registered }
        every { resolver.persistedUriPermissions } returns emptyList()
        assertFalse(access.available())
        assertTrue(runCatching { access.listFiles("~/workspace") }.exceptionOrNull() is SecurityException)
        every { resolver.persistedUriPermissions } returns listOf(permission)
        registered = false
        assertTrue(runCatching { access.readFile("file") }.exceptionOrNull() is SecurityException)
        verify(exactly = 0) { resolver.query(any(), any(), null, null, null) }
    }

    @Test fun readsUsingGrantedTreeAndRejectsSiblingIds() {
        val access = SafTreeFileAccess(context, root, uri, "/root") { true }
        every { resolver.persistedUriPermissions } returns listOf(permission)
        val parent = DocumentsContract.buildDocumentUriUsingTree(uri, "primary:Sample")
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(uri, "primary:Sample")
        val file = DocumentsContract.buildDocumentUriUsingTree(uri, "primary:Sample/demo.txt")
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS)
        every { resolver.query(parent, any(), null, null, null) } answers {
            MatrixCursor(columns).apply { addRow(arrayOf<Any>("primary:Sample", "Sample", Document.MIME_TYPE_DIR, 0, 0, Document.FLAG_DIR_SUPPORTS_CREATE)) }
        }
        var childId = "primary:Sample/demo.txt"
        every { resolver.query(children, any(), null, null, null) } answers {
            MatrixCursor(columns).apply { addRow(arrayOf<Any>(childId, "demo.txt", "text/plain", 2, 0, Document.FLAG_SUPPORTS_WRITE)) }
        }
        every { resolver.openInputStream(file) } answers { "ok".byteInputStream() }
        assertTrue(access.available())
        assertEquals("demo.txt", access.listFiles("~/workspace").single().name)
        assertEquals("ok", access.readFile("demo.txt"))
        childId = "primary:Sibling/demo.txt"
        assertTrue(runCatching { access.readFile("demo.txt") }.isFailure)
        assertTrue(runCatching { access.deleteRecursively("~/workspace") }.isFailure)
        verify(exactly = 1) { resolver.openInputStream(file) }
    }
}
