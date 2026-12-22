package com.aharou.feature.workspace.domain

import com.aharou.feature.agent.domain.container.ContainerInstaller
import com.aharou.feature.agent.domain.container.ContainerProfile
import com.aharou.feature.agent.domain.container.ContainerProfileResolver
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/**
 * WorkspacePathMapper：容器路径 ↔ 宿主真实路径互转。
 * 固定环境：宿主工作区=/data/ws、AI 配置目录=/data/aicode、rootfs=/data/rootfs、容器 home=/root。
 */
class WorkspacePathMapperTest {

    @get:Rule val tmp = TemporaryFolder()

    private val workspaceRepository: WorkspaceRepository = mockk()
    private val containerInstaller: ContainerInstaller = mockk()

    private val profileResolver: ContainerProfileResolver = mockk()
    private val pathHomeResolver: PathHomeResolver = mockk()

    private val wsRoot = "/data/ws"
    private val wsA = "/data/ws-a"
    private val wsB = "/data/ws-b"
    private val aicodeDir = "/data/aicode"
    private val rootfsDir = "/data/rootfs"
    private val sharedDir = "/data/shared"
    private val home = "/root"

    private fun newMapper(): WorkspacePathMapper {
        every { workspaceRepository.currentPath() } returns wsRoot
        every { containerInstaller.aharouDir } returns File(aicodeDir)
        every { containerInstaller.rootfsDirFor(any()) } returns File(rootfsDir)
        every { containerInstaller.sharedDir } returns File(sharedDir)
        every { profileResolver.forWorkspace(any()) } returns ContainerProfile.BUILTIN_ALPINE
        every { pathHomeResolver.home() } returns home
        // expandHome 保持真实展开语义，让 toHostFile 里的 ~ 前缀与生产行为一致
        every { pathHomeResolver.expandHome(any()) } answers {
            val p = firstArg<String>()
            when {
                p == "~" -> pathHomeResolver.home()
                p.startsWith("~/") -> pathHomeResolver.home().trimEnd('/') + p.removePrefix("~")
                else -> p
            }
        }
        return WorkspacePathMapper(workspaceRepository, containerInstaller, profileResolver, pathHomeResolver)
    }

    @Test
    fun mountedFilesUseTheWholeSuffixForReadWriteRenameAndDeletion() {
        val mapper = newMapper()
        val source = tmp.newFolder("source")
        val album = source.resolve("album/旅行 01").apply { mkdirs() }
        val sibling = source.resolve("keep.txt").apply { writeText("keep") }
        album.resolve("item.txt").writeText("original")
        album.resolve(".hidden").writeText("hidden")
        every { profileResolver.forWorkspace(wsRoot) } returns ContainerProfile.BUILTIN_ALPINE.copy(
            extraBindings = listOf("$source:/mnt/photos/")
        )
        val files = LocalFileAccess(mapper)
        val dir = "/mnt/photos/album/旅行 01"
        assertEquals(source, mapper.resolveFile("/mnt/photos"))
        assertEquals(album, mapper.resolveFile(dir))
        assertEquals(setOf("item.txt", ".hidden"), files.listFiles(dir).map { it.name }.toSet())
        assertEquals("original", files.readFile("$dir/item.txt"))
        files.writeFile("$dir/item.txt", "updated")
        files.rename("$dir/item.txt", "$dir/new.txt")
        assertEquals("updated", album.resolve("new.txt").readText())
        files.delete("$dir/new.txt")
        assertFalse(album.resolve("new.txt").exists())
        assertTrue(album.resolve(".hidden").exists())
        files.deleteRecursively(dir)
        assertFalse(album.exists())
        assertTrue(source.resolve("album").isDirectory)
        assertEquals("keep", sibling.readText())
    }

    @Test
    fun deletingOrReplacingMountEntryNeverRemovesSourceDirectory() {
        val mapper = newMapper()
        val source = tmp.newFolder("mounted")
        val original = source.resolve("keep").apply { writeText("original") }
        val other = tmp.newFolder("other")
        other.resolve("input").writeText("new")
        every { profileResolver.forWorkspace(wsRoot) } returns ContainerProfile.BUILTIN_ALPINE.copy(
            extraBindings = listOf("$source:/mnt/photos", "$other:/mnt/other")
        )
        val files = LocalFileAccess(mapper)
        assertThrows(java.nio.file.FileSystemException::class.java) { files.deleteRecursively("/mnt/photos/") }
        assertThrows(java.nio.file.FileSystemException::class.java) { files.rename("/mnt/photos", "/mnt/other/new") }
        assertThrows(java.nio.file.FileSystemException::class.java) {
            files.copy("/mnt/other/input", "/mnt/photos", overwrite = true)
        }
        assertEquals("original", original.readText())
    }

    @Test
    fun nestedMountsOverlayTheirParentAndExposeMissingAncestors() {
        val mapper = newMapper()
        val rootfs = tmp.newFolder("rootfs")
        val source = tmp.newFolder("photos")
        val overlay = tmp.newFolder("newAlbum")
        source.resolve("album").writeText("shadowed")
        source.resolve("album2").writeText("sibling")
        overlay.resolve("item").writeText("mounted")
        every { containerInstaller.rootfsDirFor(any()) } returns rootfs
        every { profileResolver.forWorkspace(wsRoot) } returns ContainerProfile.BUILTIN_ALPINE.copy(
            extraBindings = listOf("$source:/mnt/share", "$overlay:/mnt/share/album", "invalid")
        )
        val files = LocalFileAccess(mapper)
        assertEquals(listOf("mnt"), files.listFiles("/").map { it.name })
        assertTrue(files.exists("/mnt"))
        assertTrue(files.isDirectory("/mnt"))
        assertEquals("share", files.listFiles("/mnt").single().name)
        assertTrue(files.listFiles("/mnt/share").single { it.name == "album" }.isDirectory)
        assertEquals("mounted", files.readFile("/mnt/share/album/item"))
        assertEquals("sibling", files.readFile("/mnt/share/album2"))
        assertEquals("/mnt/share/album/item", mapper.toContainerPath(overlay.resolve("item").absolutePath))
        assertEquals(setOf("share/album/item", "share/album2"), files.listFilesRecursive("/mnt", 3).toSet())
        assertEquals(listOf("share/album2"), files.listFilesRecursive("/mnt", 2))
        assertFalse(rootfs.resolve("mnt").exists())
    }

    @Test
    fun boundWorkspacesAndSameIdRemountUseCurrentProfileInBothDirections() {
        val mapper = newMapper()
        val a = tmp.newFolder("a")
        val b = tmp.newFolder("b")
        val replacement = tmp.newFolder("replacement")
        val profile = ContainerProfile.BUILTIN_ALPINE.copy(id = "selected", extraBindings = listOf("$a:/mnt/data"))
        var selected = profile
        every { profileResolver.forWorkspace(wsA) } answers { selected }
        every { profileResolver.forWorkspace(wsB) } returns profile.copy(id = "second", extraBindings = listOf("$b:/mnt/data"))
        every { containerInstaller.rootfsDirFor(any()) } answers { File(tmp.root, firstArg<ContainerProfile>().id) }
        val base = LocalFileAccess(mapper)
        val first = base.forWorkspace(wsA)
        val second = base.forWorkspace(wsB)
        val guest = "/mnt/data/sub/file"
        assertEquals(a.resolve("sub/file"), first.copyToLocal(guest))
        assertEquals(b.resolve("sub/file"), second.copyToLocal(guest))
        selected = profile.copy(extraBindings = listOf("$replacement:/mnt/data"))
        assertEquals(replacement.resolve("sub/file"), first.copyToLocal(guest))
        assertEquals(guest, mapper.toContainerPath(replacement.resolve("sub/file").path, wsA))
        assertEquals(b.resolve("sub/file"), second.copyToLocal(guest))
        assertEquals(tmp.root.resolve("second/etc"), mapper.resolveFile("/etc", wsB))
        assertEquals(tmp.root.resolve("selected/mnt/database"), mapper.resolveFile("/mnt/database", wsA))
    }

    @Test
    fun localLinksKeepHostMeaningAndDeletingALinkLeavesTheTargetIntact() {
        val mapper = newMapper()
        val source = tmp.newFolder("files")
        val sub = source.resolve("nested").apply { mkdirs() }
        val target = sub.resolve("target").apply { writeText("keep") }
        val link = source.resolve("link")
        Files.createSymbolicLink(link.toPath(), target.toPath())
        every { profileResolver.forWorkspace(wsRoot) } returns ContainerProfile.BUILTIN_ALPINE.copy(
            extraBindings = listOf("$source:/root/workspace/share")
        )
        val files = LocalFileAccess(mapper)
        assertEquals("keep", files.readFile("~/workspace/share/link"))
        assertEquals("keep", files.readFile("share/nested/target"))
        files.deleteRecursively("~/workspace/share/link")
        assertFalse(Files.isSymbolicLink(link.toPath()))
        assertEquals("keep", target.readText())
        assertThrows(IllegalArgumentException::class.java) { mapper.resolveFile("~/workspace/share/../other") }
    }

    // ---------- toHostFile：容器路径 → 宿主文件 ----------

    @Test
    fun toHostFile_workspaceRootTilde_mapsToHostWorkspaceRoot() {
        assertEquals(File(wsRoot), newMapper().toHostFile("~/workspace"))
        assertEquals(File(wsRoot), newMapper().toHostFile("~/workspace/"))
    }

    @Test
    fun toHostFile_workspaceRootExpandedForm_mapsToHostWorkspaceRoot() {
        assertEquals(File(wsRoot), newMapper().toHostFile("$home/workspace"))
        assertEquals(File(wsRoot), newMapper().toHostFile("$home/workspace/"))
    }

    @Test
    fun toHostFile_workspaceChild_mapsUnderHostWorkspace() {
        assertEquals(File(wsRoot, "src/Main.kt"), newMapper().toHostFile("~/workspace/src/Main.kt"))
        assertEquals(File(wsRoot, "app/build.gradle.kts"), newMapper().toHostFile("$home/workspace/app/build.gradle.kts"))
    }

    @Test
    fun toHostFile_aicodeRoot_mapsToAicodeDir() {
        assertEquals(File(aicodeDir), newMapper().toHostFile("/root/.aicode"))
    }

    @Test
    fun toHostFile_aicodeChild_mapsUnderAicodeDir() {
        assertEquals(File(aicodeDir, "skills/x/SKILL.md"), newMapper().toHostFile("/root/.aicode/skills/x/SKILL.md"))
    }

    @Test
    fun toHostFile_otherAbsolutePath_mapsToRootfs() {
        assertEquals(File(rootfsDir, "etc/hosts"), newMapper().toHostFile("/etc/hosts"))
        // /root 本身不在工作区/配置目录前缀下，走通用绝对路径规则落到 rootfs
        assertEquals(File(rootfsDir, "root"), newMapper().toHostFile("/root"))
    }

    @Test
    fun toHostFile_sharedRoot_mapsToSharedDir() {
        assertEquals(File(sharedDir), newMapper().toHostFile("/root/shared"))
        assertEquals(File(sharedDir), newMapper().toHostFile("/root/shared/"))
    }

    @Test
    fun toHostFile_sharedChild_mapsUnderSharedDir() {
        assertEquals(File(sharedDir, "notes/a.md"), newMapper().toHostFile("/root/shared/notes/a.md"))
    }

    @Test
    fun toHostFile_relativePath_hangsUnderWorkspaceRoot() {
        assertEquals(File(wsRoot, "src/Main.kt"), newMapper().toHostFile("src/Main.kt"))
    }

    @Test
    fun toHostFile_inputIsTrimmed() {
        assertEquals(File(wsRoot), newMapper().toHostFile("  ~/workspace  "))
    }

    // ---------- toContainerPath：宿主路径 → 容器路径 ----------

    @Test
    fun toContainerPath_workspaceRoot_mapsToContainerRoot() {
        assertEquals("~/workspace", newMapper().toContainerPath(wsRoot))
    }

    @Test
    fun toContainerPath_workspaceChild_mapsToContainerForm() {
        assertEquals("~/workspace/src/Main.kt", newMapper().toContainerPath("$wsRoot/src/Main.kt"))
    }

    @Test
    fun toContainerPath_expandedHomeForm_mapsToContainerForm() {
        assertEquals("~/workspace", newMapper().toContainerPath("$home/workspace"))
        assertEquals("~/workspace/a.txt", newMapper().toContainerPath("$home/workspace/a.txt"))
    }

    @Test
    fun toContainerPath_aharou_mapsToAharouRootForm() {
        assertEquals("/root/.aharou", newMapper().toContainerPath(aicodeDir))
        assertEquals("/root/.aharou/skills/x/SKILL.md", newMapper().toContainerPath("$aicodeDir/skills/x/SKILL.md"))
    }

    @Test
    fun toContainerPath_rootfs_mapsToContainerAbsolute() {
        assertEquals("/", newMapper().toContainerPath(rootfsDir))
        assertEquals("/etc/hosts", newMapper().toContainerPath("$rootfsDir/etc/hosts"))
    }

    @Test
    fun toContainerPath_shared_mapsToSharedRootForm() {
        assertEquals("/root/shared", newMapper().toContainerPath(sharedDir))
        assertEquals("/root/shared/notes/a.md", newMapper().toContainerPath("$sharedDir/notes/a.md"))
    }

    @Test
    fun toContainerPath_unmappedPath_unchanged() {
        assertEquals("/somewhere/else", newMapper().toContainerPath("/somewhere/else"))
    }

    // ---------- 会话绑定工作区 ----------
    // 本单例被多个会话共享，工作区必须由调用方传进来；全局「当前工作区」只是没传时的回退。

    @Test
    fun toHostFile_explicitWorkspace_overridesGlobalCurrent() {
        val mapper = newMapper()
        assertEquals(File(wsB, "src/Main.kt"), mapper.toHostFile("~/workspace/src/Main.kt", wsB))
        assertEquals(File(wsB), mapper.toHostFile("~/workspace", wsB))
    }

    @Test
    fun toHostFile_relativePath_usesExplicitWorkspace() {
        assertEquals(File(wsB, "a.txt"), newMapper().toHostFile("a.txt", wsB))
    }

    @Test
    fun toHostFile_blankOrNullWorkspace_fallsBackToGlobalCurrent() {
        val mapper = newMapper()
        assertEquals(File(wsRoot, "a.txt"), mapper.toHostFile("~/workspace/a.txt", null))
        assertEquals(File(wsRoot, "a.txt"), mapper.toHostFile("~/workspace/a.txt", ""))
        assertEquals(File(wsRoot, "a.txt"), mapper.toHostFile("~/workspace/a.txt", "   "))
    }

    @Test
    fun toHostFile_explicitWorkspace_stillRejectsEscape() {
        assertThrows(IllegalArgumentException::class.java) {
            newMapper().toHostFile("~/workspace/../../shared_prefs/x.xml", wsB)
        }
    }

    @Test
    fun toContainerPath_explicitWorkspace_mapsToContainerForm() {
        assertEquals("~/workspace/a.txt", newMapper().toContainerPath("$wsB/a.txt", wsB))
    }

    @Test
    fun toContainerPath_otherWorkspace_notTreatedAsCurrent() {
        // 既不是全局当前也不是绑定目标的工作区，不能被当成 ~/workspace 回显
        assertEquals("$wsA/a.txt", newMapper().toContainerPath("$wsA/a.txt", wsB))
    }
}
