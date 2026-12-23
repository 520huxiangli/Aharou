package com.aharou.feature.agent.domain.prompt

import android.content.Context
import com.aharou.feature.agent.domain.container.ContainerInstaller
import com.aharou.feature.workspace.domain.ProjectAharouRoot
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PromptFragmentCatalogTest {
    @get:Rule val temp = TemporaryFolder()

    private fun catalog(home: File, vararg builtin: String): PromptFragmentCatalog {
        val installer = mockk<ContainerInstaller> { every { aharouDir } returns home }
        val roots = mockk<ProjectAharouRoot> {
            every { forPath(any()) } answers { File(firstArg<String>(), ".aharou") }
        }
        val context = mockk<Context> { every { assets.list("prompts") } returns builtin.toList().toTypedArray() }
        return PromptFragmentCatalog(context, installer, roots, PromptFileResolver(context, installer, roots))
    }

    @Test
    fun editingGlobalFragmentCanCreateSameNumberProjectOverride() {
        val home = temp.newFolder("home")
        val project = temp.newFolder("project")
        val globalFile = File(home, "prompts.custom/35-global.md").apply {
            parentFile!!.mkdirs()
            writeText("global")
        }
        val catalog = catalog(home)

        assertTrue(catalog.saveOverride(35, "project", "project", project.path, PromptFragmentSource.PROJECT, 35,
            PromptFragment(35, "global", PromptFragmentSource.GLOBAL, "global", globalFile, "")))
        assertEquals("project", File(project, ".aharou/prompts.custom/35-project.md").readText())
        assertEquals("global", globalFile.readText())
    }

    @Test
    fun renumberMovesDisabledMarkerAndOrderEntry() {
        val home = temp.newFolder("home")
        val oldFile = File(home, "prompts.custom/35-global.md").apply {
            parentFile!!.mkdirs()
            writeText("global")
        }
        val dir = oldFile.parentFile!!
        PromptFragmentResolver.setDisabled(dir, 35, true)
        PromptFragmentResolver.orderFile(dir).writeText("35\n50")
        val catalog = catalog(home)
        val old = PromptFragment(35, "global", PromptFragmentSource.GLOBAL, "global", oldFile, "", enabled = false)

        assertTrue(catalog.saveOverride(36, "global", "updated", null, PromptFragmentSource.GLOBAL, 35, old))
        assertFalse(oldFile.exists())
        assertEquals(setOf(36), PromptFragmentResolver.disabledNumbers(dir))
        assertEquals(listOf(36, 50), PromptFragmentResolver.readOrder(dir))
    }

    @Test
    fun projectRenumberInheritsGlobalDisableWithoutChangingOtherWorkspaces() {
        val home = temp.newFolder("home")
        val project = temp.newFolder("project")
        val dir = File(project, ".aharou/prompts.custom").apply { mkdirs() }
        File(dir, "35-project.md").writeText("project")
        val catalog = catalog(home)
        assertTrue(catalog.setFragmentEnabled(35, false, project.path))
        val original = catalog.list(project.path).single()
        assertFalse(original.enabled)
        assertTrue(catalog.saveOverride(36, "changed", "new", project.path, PromptFragmentSource.PROJECT, 35, original))
        assertFalse(catalog.list(project.path).single().enabled)
        assertEquals(setOf(36), PromptFragmentResolver.disabledNumbers(dir))
        assertEquals(setOf(35), PromptFragmentResolver.disabledNumbers(File(home, "prompts.custom")))
        assertTrue(catalog.setFragmentEnabled(36, true, project.path))
        assertEquals("new", catalog.renderStatic(project.path))
    }

    @Test
    fun reorderKeepsDisabledBuiltinAndDoesNotCopyOrDeleteOtherLayers() {
        val home = temp.newFolder("home")
        val project = temp.newFolder("project")
        val global = File(home, "prompts.custom").apply { mkdirs() }
        val local = File(home, "prompts").apply { mkdirs() }
        val dir = File(project, ".aharou/prompts.custom").apply { mkdirs() }
        File(local, "10-builtin.md").writeText("builtin")
        File(global, "20-global.md").writeText("global")
        File(global, "30-shadow.md").writeText("shadow")
        File(dir, "30-project.md").writeText("project")
        val catalog = catalog(home, "10-builtin.md")
        assertTrue(catalog.setFragmentEnabled(10, false, project.path))
        val items = catalog.list(project.path)
        assertFalse(catalog.reorder(items.drop(1), project.path))
        assertTrue(catalog.reorder(items.reversed(), project.path))
        assertEquals(listOf(30, 20, 10), PromptFragmentResolver.readOrder(dir))
        assertEquals("project\n\nglobal", catalog.renderStatic(project.path))
        assertTrue(catalog.setFragmentEnabled(10, true, project.path))
        assertEquals("project\n\nglobal\n\nbuiltin", catalog.renderStatic(project.path))
        assertEquals(setOf("30-project.md", ".order"), dir.list().orEmpty().toSet())
        assertEquals("shadow", File(global, "30-shadow.md").readText())
        assertFalse(PromptFragmentResolver.orderFile(global).exists())
        assertFalse(catalog.saveOverride(20, "new", "new", project.path))
        assertFalse(catalog.saveOverride(10, "new", "new", project.path, previousNumber = 30))
        assertEquals("project", File(dir, "30-project.md").readText())
    }

    @Test
    fun auxReadsProjectChangesAndDisabledMarkersWithoutRecreatingResolver() {
        val home = temp.newFolder("home")
        val project = temp.newFolder("project")
        val installer = mockk<ContainerInstaller> { every { aharouDir } returns home }
        val roots = mockk<ProjectAharouRoot> { every { forPath(project.path) } returns File(project, ".aharou") }
        val resolver = PromptFileResolver(mockk(), installer, roots)
        val name = "agent/plan-mode.md"
        File(home, "prompts.custom/$name").apply { parentFile!!.mkdirs(); writeText("global") }
        val dir = File(project, ".aharou/prompts.custom")
        val file = File(dir, name).apply { parentFile!!.mkdirs(); writeText("project") }
        assertEquals("global", resolver.resolve(name))
        assertEquals("project", resolver.resolve(name, project.path))
        file.writeText("updated")
        assertEquals("updated", resolver.resolve(name, project.path))
        assertTrue(PromptFragmentResolver.setNamedDisabled(dir, name, true))
        assertEquals("", resolver.resolve(name, project.path))
        assertEquals(PromptFragmentSource.PROJECT to "updated", resolver.resolveRaw(name, project.path))
        assertEquals("global", resolver.resolve(name))
    }

    @Test
    fun resetTargetsIncludeShadowedFilesAndRejectChangedSnapshot() {
        val home = temp.newFolder("home")
        val project = temp.newFolder("project")
        val globalFile = File(home, "prompts.custom/35-global.md").apply {
            parentFile!!.mkdirs()
            writeText("global")
        }
        val projectFile = File(project, ".aharou/prompts.custom/35-project.md").apply {
            parentFile!!.mkdirs()
            writeText("project")
        }
        val catalog = catalog(home)
        val targets = catalog.resetTargets(project.path, catalog.list(project.path))
        assertEquals(setOf(globalFile, projectFile), targets.mapNotNull { it.file }.toSet())

        globalFile.writeText("changed after confirmation")
        assertFalse(catalog.deleteOverrides(project.path, targets, reset = true))
        assertTrue(globalFile.isFile)
        assertTrue(projectFile.isFile)
    }
}
