package com.aharou.core.pure

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 容器升级保留用户数据的性质用例。
 *
 * 全部跑在真实临时目录上，不需要 Android——[ContainerUserDataPreserve] 只用 java.io/java.nio
 * 就是为了这个。
 */
class ContainerUserDataPreserveTest {

    private val tempRoots = mutableListOf<File>()

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().also { tempRoots += it }

    private fun write(file: File, text: String) {
        file.parentFile?.mkdirs()
        file.writeText(text)
    }

    @After
    fun cleanUp() {
        tempRoots.forEach { runCatching { it.deleteRecursively() } }
    }

    @Test
    fun movesUserDataOutAndSkipsSystemDirs() {
        val rootfs = tempDir("rootfs")
        write(File(rootfs, "root/.gradle/cache.bin"), "cache")
        write(File(rootfs, "usr/local/lib/node_modules/x.js"), "x")
        write(File(rootfs, "etc/os-release"), "alpine")
        val staging = File(rootfs.parentFile, "${rootfs.name}.preserve")

        val moved = preserveUserData(rootfs, staging)

        assertEquals(listOf("root", "usr/local"), moved)
        assertFalse(File(rootfs, "root").exists())
        // 系统目录原封不动，留在原地等重建时被删。
        assertTrue(File(rootfs, "etc/os-release").exists())
        assertTrue(File(staging, "root/.gradle/cache.bin").exists())
    }

    @Test
    fun restoreKeepsSystemFilesAndBringsUserOnesBack() {
        val rootfs = tempDir("rootfs")
        val staging = File(rootfs.parentFile, "${rootfs.name}.preserve")
        write(File(staging, "root/.gradle/cache.bin"), "user-cache")
        write(File(staging, "root/.profile"), "user-profile")
        // 新解压出来的树：/root 已存在且有系统 .profile。
        write(File(rootfs, "root/.profile"), "system-profile")

        restoreUserData(rootfs, staging)

        assertEquals("user-cache", File(rootfs, "root/.gradle/cache.bin").readText())
        // 同名冲突保留系统版本，不覆盖新 rootfs。
        assertEquals("system-profile", File(rootfs, "root/.profile").readText())
        assertFalse(staging.exists())
    }

    @Test
    fun leftoverStagingIsMergedBeforeNextPreserve() {
        val rootfs = tempDir("rootfs")
        val staging = File(rootfs.parentFile, "${rootfs.name}.preserve")
        // 上次升级中途断掉：数据只在 staging 里。
        write(File(staging, "root/kept.txt"), "survived")
        write(File(rootfs, "root/current.txt"), "current")

        preserveUserData(rootfs, staging)

        // 先合并回 rootfs，再整棵搬出，两份都在。
        val result = File(staging, "root")
        assertTrue(File(result, "kept.txt").exists())
        assertTrue(File(result, "current.txt").exists())
    }

    @Test
    fun missingDirectoriesAreSimplySkipped() {
        val rootfs = tempDir("rootfs")
        write(File(rootfs, "etc/os-release"), "alpine")
        val staging = File(rootfs.parentFile, "${rootfs.name}.preserve")

        assertEquals(emptyList<String>(), preserveUserData(rootfs, staging))
        assertFalse(staging.exists())
    }

    @Test
    fun purgeTargetCheckRejectsSiblingProjectDir() {
        val filesDir = tempDir("files")
        assertTrue(isContainerRootfsDir(File(filesDir, "rootfs"), filesDir))
        assertTrue(isContainerRootfsDir(File(filesDir, "rootfs_custom1"), filesDir))
        assertFalse(isContainerRootfsDir(File(filesDir, "projects"), filesDir))
        assertFalse(isContainerRootfsDir(File(filesDir, "rootfs.preserve"), filesDir))
        assertFalse(isContainerRootfsDir(filesDir, filesDir))
        assertFalse(isContainerRootfsDir(File(filesDir, "sub/rootfs"), filesDir))
    }
}
