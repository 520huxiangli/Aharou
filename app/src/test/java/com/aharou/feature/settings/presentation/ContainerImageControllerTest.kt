package com.aharou.feature.settings.presentation

import com.aharou.feature.settings.data.remote.ContainerImageDownloader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ContainerImageControllerTest {
    @get:Rule val folder = TemporaryFolder()
    private val uuid = "a0aa185b-2508-45bc-87fb-5a3980ab6884"
    private val archive = "download_debian-13_13.8 (trixie)_1797400000000.tar.xz"
    private fun partial(name: String) = ".$name.$uuid.part"

    @Test fun `清理孤立镜像及隐藏半成品但不碰近似文件和目录`() {
        val stale = listOf(archive, partial(archive), partial("download_alpine_3.24_123.tar.gz"), "download_x_1_123.tgz")
            .map { folder.newFile(it).apply { writeBytes(ByteArray(7)) } }
        val unrelated = listOf(
            "download_notes.txt", ".download_notes.$uuid.part", ".$archive.bad.part",
            ".$archive.$uuid.part.bak", "$archive.$uuid.part", partial("import_$archive"),
            partial("download_x_1_abc.tar.gz"), partial("download_x_1_123.zip")
        ).map { folder.newFile(it) }
        val directory = folder.newFolder(partial("download_x_1_124.tgz"))

        assertEquals(ImageSweepResult(4, 28L), sweepImageDownloads(folder.root, emptySet(), emptySet()))
        stale.forEach { assertFalse(it.exists()) }
        unrelated.forEach { assertTrue(it.isFile) }
        assertTrue(directory.isDirectory)
    }

    @Test fun `重启后保留稳定断点但清理旧随机临时文件与孤立成品`() {
        val name = "download_debian-13_13.8_src-aharou.tar.xz"
        val resume = ContainerImageDownloader.partialFileFor(folder.root, name).apply { writeText("prefix") }
        val legacy = folder.newFile(partial(archive)).apply { writeText("old") }
        val orphan = folder.newFile(name).apply { writeText("orphan") }

        assertEquals(ImageSweepResult(2, 9L), sweepImageDownloads(folder.root, emptySet(), emptySet()))
        assertEquals("prefix", resume.readText())
        assertFalse(legacy.exists())
        assertFalse(orphan.exists())
    }

    @Test fun `下载中的多个目标及其临时文件与已有引用均保留`() {
        val active = setOf(archive, "download_x_2_456.tgz")
        val activeFiles = active.flatMap { listOf(it, partial(it)) }.map { folder.newFile(it) }
        val recorded = folder.newFile("download_x_2_123.tgz")
        val referenced = folder.newFile("download_x_2_124.tgz")
        val keep = setOf(recorded.absolutePath, referenced.absolutePath)
        val stale = folder.newFile(partial("download_x_2_125.tgz"))

        assertEquals(ImageSweepResult(1, 0L), sweepImageDownloads(folder.root, keep, active))
        (activeFiles + recorded + referenced).forEach { assertTrue(it.isFile) }
        assertFalse(stale.exists())
    }

    @Test fun `删除失败的数量和字节不计入释放量`() {
        val failed = folder.newFile(archive).apply { writeBytes(ByteArray(99)) }
        folder.newFile(partial(archive)).writeBytes(ByteArray(12))
        val result = sweepImageDownloads(folder.root, emptySet(), emptySet()) { it != failed && it.delete() }
        assertEquals(ImageSweepResult(1, 12L), result)
        assertTrue(failed.isFile)
    }
}
