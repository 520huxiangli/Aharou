package com.aharou.feature.agent.domain.container

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * tawcroot 命令行构造与可用性判定的纯 JVM 用例。
 *
 * 这些规则错了的后果都很安静：多传一个 proot 习惯用的选项会让 tawcroot 直接 usage(2) 退出；
 * 少一次引号转义会让带空格或单引号的工作区路径变成两条命令。
 */
class TawcrootInvocationTest {

    @Test
    fun unknownRuntimeFallsBackToProot() {
        assertEquals(ContainerRuntime.PROOT, ContainerRuntime.of(null))
        assertEquals(ContainerRuntime.PROOT, ContainerRuntime.of(""))
        assertEquals(ContainerRuntime.PROOT, ContainerRuntime.of("proroot"))
        assertEquals(ContainerRuntime.TAWCROOT, ContainerRuntime.of("tawcroot"))
    }

    @Test
    fun argvHasNoProotOnlyFlags() {
        val argv = buildTawcrootArgv(
            tawcrootBin = "/lib/libtawcroot.so",
            rootfs = "/data/rootfs",
            binds = listOf("/dev", "/proc"),
            workingDir = null,
            command = listOf("/bin/sh", "-c", "echo hi"),
        )
        assertEquals(listOf("/lib/libtawcroot.so", "-s", "-r", "/data/rootfs"), argv.take(4))
        assertTrue(argv.contains("--"))
        // proot 专属选项一个都不能出现，否则 tawcroot 直接退 2。
        assertFalse(argv.contains("-0"))
        assertFalse(argv.contains("-w"))
        assertFalse(argv.contains("--link2symlink"))
    }

    @Test
    fun workingDirectoryUsesCdPrefix() {
        val argv = buildTawcrootArgv(
            tawcrootBin = "tawcroot",
            rootfs = "/r",
            binds = listOf("/dev"),
            workingDir = "/root/workspace",
            command = listOf("/bin/bash", "-c", "ls"),
        )
        val script = argv[argv.indexOf("-c") + 1]
        assertTrue(script.contains("cd '/root/workspace' || exit 126"))
        assertTrue(script.contains("exec \"\$@\""))
        assertEquals(listOf("/bin/bash", "-c", "ls"), argv.takeLast(3))
    }

    @Test
    fun pathWithQuoteIsEscaped() {
        val argv = buildTawcrootArgv(
            tawcrootBin = "tawcroot",
            rootfs = "/r",
            binds = emptyList(),
            workingDir = "/data/my dir/it's",
            command = listOf("true"),
        )
        val script = argv[argv.indexOf("-c") + 1]
        // 单引号被拆成 '\''，整段仍是同一个参数。
        assertTrue(script.contains("'\\''"))
        assertFalse(script.contains("cd /data/my dir"))
    }

    @Test
    fun availabilityNeedsTheSoFile() {
        val dir = Files.createTempDirectory("native").toFile()
        try {
            assertFalse(isTawcrootAvailable(dir))
            File(dir, TAWCROOT_SO).writeText("stub")
            assertTrue(isTawcrootAvailable(dir))
        } finally {
            dir.deleteRecursively()
        }
    }
}
