package com.aharou.feature.browser

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 浏览器工作区边界、异步 JS 回调隔离与截图缓存清理的回归测试。
 */
class BrowserSecurityAndStateTest {

    @Test
    fun canonicalRootBoundary_rejectsDotDotTraversal() {
        val tempRoot = Files.createTempDirectory("brw_test_").toFile()
        try {
            val workspace = File(tempRoot, "projects/demo").apply { mkdirs() }
            val secretDir = File(tempRoot, "shared_prefs").apply { mkdirs() }
            val secretFile = File(secretDir, "auth.xml").apply { writeText("secret") }
            val legitFile = File(workspace, "sub/index.html").apply {
                parentFile?.mkdirs()
                writeText("<h1>ok</h1>")
            }

            assertTrue(BrowserWorkspaceFiles.isUnderRoot(legitFile, workspace))
            assertFalse(BrowserWorkspaceFiles.isUnderRoot(File(workspace, "../../shared_prefs/auth.xml"), workspace))
            assertTrue(BrowserWorkspaceFiles.isPrivateSensitivePath(null, secretFile))
            assertTrue(
                BrowserWorkspaceFiles.isPrivateSensitivePath(
                    null,
                    File(tempRoot, "aharou-global/memory/SECRETS.md"),
                ),
            )
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun uniqueFile_sanitizesPathSeparatorsAndDeduplicates() {
        val dir = Files.createTempDirectory("brw_unique_").toFile()
        try {
            val f1 = BrowserWorkspaceFiles.uniqueFile(dir, "../../evil/report.pdf")
            assertTrue(f1.isFile)
            assertEquals("report.pdf", f1.name)
            assertTrue(BrowserWorkspaceFiles.isUnderRoot(f1, dir))

            val f2 = BrowserWorkspaceFiles.uniqueFile(dir, "report.pdf")
            f2.writeText("2")
            f1.writeText("1")
            assertEquals("2", f2.readText())
            assertEquals("report-1.pdf", f2.name)
            assertEquals("~/workspace/report-1.pdf", BrowserWorkspaceFiles.formatAgentReadablePath(f2, dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun blobDownloadCallback_usesWorkspaceCapturedAtRequestStart() {
        val originalWorkspace = File("/workspaces/original")
        val switchedWorkspace = File("/workspaces/switched")
        var fallbackCalls = 0

        val resolved = downloadWorkspaceForCallback(originalWorkspace) {
            fallbackCalls++
            switchedWorkspace
        }

        assertEquals(originalWorkspace, resolved)
        assertEquals(0, fallbackCalls)
    }

    @Test
    fun blobRequests_pairWorkspacesAndConsumeOnceEvenWhenUnbound() {
        val requests = BrowserBlobRequests()
        val workspace = File("/workspaces/original")
        val bound = requests.allocate(workspace)
        val unbound = requests.allocate(null)

        assertEquals(4, java.util.UUID.fromString(bound).version())
        assertFalse(bound == unbound)
        assertNull(requests.take("1"))
        assertNull(requests.take(unbound)!!.workspace)
        assertNull(requests.take(unbound))
        assertEquals(workspace, requests.take(bound)?.workspace)
        assertNull(requests.take(bound))
    }

    @Test
    fun asyncJsSlots_onlyMatchingRandomTokenCompletesOnce() = runBlocking {
        val slots = BrowserAsyncJsSlots()
        val (first, a) = slots.allocate()
        val (second, b) = slots.allocate()
        assertEquals(4, java.util.UUID.fromString(first).version())
        assertFalse(first == second)
        assertFalse(slots.resolve("1", "unknown"))
        assertFalse(slots.reject("2", "unknown"))
        assertTrue(slots.resolve(second, "b"))
        assertFalse(slots.reject(second, "late"))
        assertFalse(a.isCompleted)
        assertTrue(slots.resolve(first, "a"))
        assertEquals("a", slots.awaitAndClear(first, a, 100L))
        assertEquals("b", slots.awaitAndClear(second, b, 100L))
        assertEquals(0, slots.activeCount())
    }

    @Test
    fun asyncJsSlots_lateCallbackFromTimedOutRequestDoesNotPolluteNextCall() = runBlocking {
        val slots = BrowserAsyncJsSlots()
        val (id1, def1) = slots.allocate()
        // 模拟第 1 条调用超时清理槽位
        val firstResult = slots.awaitAndClear(id1, def1, timeoutMs = 15L)
        assertNull(firstResult)

        val (id2, def2) = slots.allocate()
        // 第 1 条超时慢 Promise 迟到回调，不应命中第 2 条调用
        assertFalse(slots.resolve(id1, "stale_from_req_1"))
        assertFalse(def2.isCompleted)

        assertTrue(slots.resolve(id2, "fresh_from_req_2"))
        assertEquals("fresh_from_req_2", slots.awaitAndClear(id2, def2, timeoutMs = 100L))
        assertEquals(0, slots.activeCount())
    }

    @Test
    fun screenshotCleaner_keepsNewestFilesUpToLimit() {
        val dir = Files.createTempDirectory("brw_shots_").toFile()
        try {
            val baseTime = 1_700_000_000_000L
            for (i in 1..65) {
                File(dir, "screenshot_%03d.jpg".format(i)).apply {
                    writeText("img-$i")
                    setLastModified(baseTime + i * 1000L)
                }
            }
            val deleted = BrowserScreenshotCleaner.pruneNow(dir, maxKeep = 60)
            assertEquals(5, deleted)
            val remaining = dir.listFiles()?.map { it.name }?.sorted().orEmpty()
            assertEquals(60, remaining.size)
            assertFalse("screenshot_001.jpg" in remaining)
            assertFalse("screenshot_005.jpg" in remaining)
            assertTrue("screenshot_006.jpg" in remaining)
            assertTrue("screenshot_065.jpg" in remaining)
        } finally {
            dir.deleteRecursively()
        }
    }
}
