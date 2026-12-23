package com.aharou.feature.agent.domain.context

import com.aharou.feature.agent.domain.container.ContainerInstaller
import com.aharou.feature.agent.domain.prompt.PromptFileResolver
import com.aharou.feature.workspace.domain.ProjectAharouRoot
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ProjectIndexTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun projectOverrideAndDisableApplyOnlyToTheMatchingWorkspace() {
        val home = temp.newFolder("home")
        val one = temp.newFolder("one")
        val two = temp.newFolder("two")
        for (root in listOf(one, two)) {
            File(root, "settings.gradle.kts").createNewFile()
            File(root, "app/src/main/java/com/aharou/feature").mkdirs()
        }
        val installer = mockk<ContainerInstaller> { every { aharouDir } returns home }
        val roots = mockk<ProjectAharouRoot> {
            every { forPath(any()) } answers { File(firstArg<String>(), ".aharou") }
        }
        val index = ProjectIndex(PromptFileResolver(mockk(), installer, roots))
        val global = File(home, "prompts.custom/agent/project-index.md")
        global.parentFile!!.mkdirs()
        global.writeText("global")
        val project = File(one, ".aharou/prompts.custom/agent/project-index.md")
        project.parentFile!!.mkdirs()
        project.writeText("<!-- summary -->\nproject")
        assertEquals("project", index.build(one.path))
        val marker = File(one, ".aharou/prompts.custom/.disabled/project-index.md")
        marker.parentFile!!.mkdirs()
        marker.createNewFile()
        assertNull(index.build(one.path))
        assertEquals("global", index.build(two.path))
    }
}
