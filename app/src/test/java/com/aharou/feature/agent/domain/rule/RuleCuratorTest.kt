package com.aharou.feature.agent.domain.rule

import com.aharou.feature.agent.domain.prompt.PromptFileResolver
import com.aharou.feature.agent.domain.provider.AIProvider
import com.aharou.feature.agent.domain.provider.AIResponse
import com.aharou.feature.agent.domain.provider.OneShotProviderFactory
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RuleCuratorTest {
    @get:Rule val tmp = TemporaryFolder()
    private val factory = mockk<OneShotProviderFactory>()
    private val provider = mockk<AIProvider>()
    private val prompts = mockk<PromptFileResolver>()

    private fun curator(
        main: String = "updated",
        fragment: String = "merged\npart",
        rename: Boolean = true,
        duringGeneration: () -> Unit = {},
    ): RuleCurator {
        coEvery { factory.create(null) } returns provider
        every { prompts.resolve(any()) } returns "test"
        coEvery { provider.complete(any(), any(), any()) } answers {
            check(!Thread.holdsLock(RuleFiles))
            duringGeneration()
            val name = if (rename) "new.md" else "part.md"
            val merged = if (rename) """{"part.md":"new.md"}""" else "{}"
            AIResponse(
                """{"main":${JsonPrimitive(main)},"fragments":[{"name":"$name","content":${JsonPrimitive(fragment)}}],"mergedInto":$merged}"""
            )
        }
        return RuleCurator(factory, prompts)
    }

    private suspend fun assertBatchRejected(
        vararg bodyMarkers: String,
        main: String = "样例总览与补充说明",
        fragment: String = "样例附录与补充说明",
        proposedMain: String = "样例总览",
        proposedFragment: String = "样例附录",
    ) {
        val mainFile = tmp.newFile("CLAUDE.md").apply { writeText("$main\r\n") }
        val folder = tmp.newFolder("rules.d")
        val part = File(folder, "part.md").apply { writeText("$fragment  \r\n") }
        val result = curator(proposedMain, proposedFragment, rename = false).curate(tmp.root)

        coVerify(exactly = 1) { provider.complete(any(), any(), any()) }
        assertFalse(result.changed)
        assertNull(result.backupDir)
        assertEquals(setOf(mainFile, folder), tmp.root.listFiles()!!.toSet())
        assertEquals(setOf(part), folder.listFiles()!!.toSet())
        assertArrayEquals("$main\r\n".toByteArray(), mainFile.readBytes())
        assertArrayEquals("$fragment  \r\n".toByteArray(), part.readBytes())
        val error = result.error.orEmpty()
        assertTrue(error.isNotBlank())
        assertEquals("RULE_OPERATIONS_CHANGED", error)
        for (marker in bodyMarkers.toList() + listOf("样例总览", "样例附录")) {
            assertFalse(error.contains(marker))
        }
    }

    @Test
    fun rejectsReplacingInlineCommandWithDirections() = runBlocking {
        assertBatchRejected(
            "绘制图形", "shapetool", "hexagon", "参阅绘图指南",
            main = "绘制图形时执行 `shapetool draw --shape hexagon`。",
            proposedMain = "参阅绘图指南。",
        )
    }

    @Test
    fun rejectsReorderedInlineCommandsOnSameLine() = runBlocking {
        assertBatchRejected(
            "shapetool", "draw", "export",
            main = "先 `shapetool draw`，再 `shapetool export`。",
            proposedMain = "先 `shapetool export`，再 `shapetool draw`。",
        )
    }

    @Test
    fun rejectsChangedArgumentInsideFencedFragment() = runBlocking {
        assertBatchRejected(
            "shapetool", "--palette", "amber", "violet",
            fragment = "```sh\nshapetool draw --palette amber\n```",
            proposedFragment = "```sh\nshapetool draw --palette violet\n```",
        )
    }

    @Test
    fun rejectsLostBareHomePath() = runBlocking {
        assertBatchRejected(
            "纸片模板", "paper-demo", "folds", "模板目录",
            main = "纸片模板位于 ~/paper-demo/folds.txt 。",
            proposedMain = "请查看模板目录。",
        )
    }

    @Test
    fun rejectsLostBareCommandEvenWhenPathRemains() = runBlocking {
        assertBatchRejected(
            "paper-demo", "foldtool", "--preview",
            fragment = "~/paper-demo/foldtool --preview",
            proposedFragment = "工具位置为 ~/paper-demo/foldtool 。",
        )
    }

    @Test
    fun rejectsDroppedArgumentFromBareCommand() = runBlocking {
        assertBatchRejected(
            "shapetool", "--shape", "hexagon", "--outline",
            main = "shapetool draw --shape hexagon --outline",
            proposedMain = "shapetool draw --shape hexagon",
        )
    }

    @Test
    fun rejectsChangingPositionalArgumentOnContinuationLine() = runBlocking {
        assertBatchRejected(
            "shapetool", "hexagon", "square",
            main = "shapetool draw \\\n  hexagon",
            proposedMain = "shapetool draw \\\n  square",
        )
    }

    @Test
    fun allowsEditingOrdinaryMarkdownHeading() = runBlocking {
        tmp.newFile("AGENTS.md").writeText("# 纸片折叠流程概述\n说明")
        val result = curator(main = "# 折纸\n说明").curate(tmp.root)
        assertTrue(result.changed)
    }

    private val steps = "1. 展开方纸\n2. 标出中线\n3. 沿线对折"

    @Test
    fun rejectsMissingNumberedStep() = runBlocking {
        assertBatchRejected(
            "展开方纸", "标出中线", "沿线对折",
            fragment = steps,
            proposedFragment = "1. 展开方纸\n2. 沿线对折",
        )
    }

    @Test
    fun rejectsReorderedStepsEvenWhenEveryLineRemains() = runBlocking {
        assertBatchRejected(
            "展开方纸", "标出中线", "沿线对折",
            fragment = steps,
            proposedFragment = "1. 展开方纸\n3. 沿线对折\n2. 标出中线",
        )
    }

    @Test
    fun missingOrdinaryFragmentCannotBeHiddenByCommandRetention() = runBlocking {
        val main = tmp.newFile("AGENTS.md").apply { writeText("Root policy") }
        val folder = tmp.newFolder("rules.d")
        val part = File(folder, "ordinary.md").apply { writeText("Ordinary policy with unique sentence.") }
        coEvery { factory.create(null) } returns provider
        every { prompts.resolve(any()) } returns "test"
        coEvery { provider.complete(any(), any(), any()) } returns AIResponse(
            """{"main":"Root policy updated","fragments":[{"name":"new.md","content":"Something else."}],"mergedInto":{"ordinary.md":"new.md"}}"""
        )
        val result = RuleCurator(factory, prompts).curate(tmp.root)
        assertFalse(result.changed)
        assertEquals("Root policy", main.readText())
        assertEquals("Ordinary policy with unique sentence.", part.readText())
    }

    @Test
    fun allowsMovingCommandAndWholeProcedureWhileShorteningProse() = runBlocking {
        val command = "`shapetool draw --shape hexagon`"
        val main = tmp.newFile("CLAUDE.md").apply { writeText("以下是绘图示例的详细说明。\n$command") }
        val folder = tmp.newFolder("rules.d")
        File(folder, "part.md").writeText(steps)
        val moved = "$command\n\n$steps"
        val result = curator("绘图示例。", moved).curate(tmp.root)

        assertTrue(result.changed)
        assertNull(result.error)
        assertEquals("绘图示例。\n", main.readText())
        val destination = File(folder, "new.md")
        assertEquals(setOf(destination), folder.listFiles()!!.toSet())
        assertEquals("$moved\n", destination.readText())
    }

    @Test
    fun allowsMergingIdenticalCommandsAcrossFiles() = runBlocking {
        val command = "`shapetool draw --shape hexagon`"
        val main = tmp.newFile("CLAUDE.md").apply { writeText("绘图示例。\n$command") }
        val folder = tmp.newFolder("rules.d")
        File(folder, "part.md").writeText(command)
        val result = curator("绘图示例。", command).curate(tmp.root)

        assertTrue(result.changed)
        assertNull(result.error)
        assertEquals("绘图示例。\n", main.readText())
        val destination = File(folder, "new.md")
        assertEquals(setOf(destination), folder.listFiles()!!.toSet())
        assertEquals("$command\n", destination.readText())
    }

    @Test
    fun changesDuringGenerationAbortBeforeBackupOrWrite() = runBlocking {
        for (change in listOf("main", "priority", "deleteMain", "fragment", "add", "delete", "rename")) {
            val dir = tmp.newFolder(change)
            val main = File(dir, "CLAUDE.md").apply { writeText("original\r\n") }
            val folder = File(dir, "rules.d").apply { mkdir() }
            val part = File(folder, "part.md").apply { writeText("part\n") }
            lateinit var userFiles: RuleSnapshot
            val result = curator {
                when (change) {
                    "main" -> main.writeText("original\n")
                    "priority" -> File(dir, "AGENTS.md").writeBytes(main.readBytes())
                    "deleteMain" -> check(main.delete())
                    "fragment" -> part.writeText("part \n")
                    "add" -> File(folder, "added.md").writeText("new")
                    "delete" -> check(part.delete())
                    "rename" -> check(part.renameTo(File(folder, "renamed.md")))
                }
                userFiles = RuleFiles.snapshot(dir)
            }.curate(dir)
            assertFalse(change, result.changed)
            assertTrue(change, userFiles.matches(RuleFiles.snapshot(dir)))
            assertFalse(change, File(dir, ".aharou").exists())
        }
    }

    @Test
    fun existingLegacyNameCanSurviveCurationButNewInvalidNameIsRejected() = runBlocking {
        val main = tmp.newFile("AGENTS.md").apply { writeText("Root") }
        val legacy = File(tmp.newFolder("rules.d"), "旧 规则.md").apply { writeText("Policy") }
        val subject = curator()
        coEvery { provider.complete(any(), any(), any()) } returns AIResponse(
            """{"main":"Updated","fragments":[{"name":"旧 规则.md","content":"Policy"}]}"""
        )
        assertTrue(subject.curate(tmp.root).changed)
        assertEquals("Updated\n", main.readText())
        assertEquals("Policy\n", legacy.readText())
        coEvery { provider.complete(any(), any(), any()) } returns AIResponse(
            """{"main":"Changed","fragments":[{"name":"旧 规则.md","content":"Policy"},{"name":"../escape.md","content":"other"}]}"""
        )
        val rejected = subject.curate(tmp.root)
        assertFalse(rejected.changed)
        assertNotNull(rejected.error)
        assertEquals("Updated\n", main.readText())
        assertFalse(File(tmp.root, "escape.md").exists())
    }

    @Test
    fun missingFragmentsFieldDoesNotClearExistingFiles() = runBlocking {
        val main = tmp.newFile("AGENTS.md").apply { writeText("original") }
        val folder = tmp.newFolder("rules.d")
        val part = File(folder, "part.md").apply { writeText("ordinary rule") }
        coEvery { factory.create(null) } returns provider
        every { prompts.resolve(any()) } returns "test"
        coEvery { provider.complete(any(), any(), any()) } returns AIResponse("""{"main":"updated"}""")
        val result = RuleCurator(factory, prompts).curate(tmp.root)
        assertFalse(result.changed)
        assertNotNull(result.error)
        assertEquals("original", main.readText())
        assertEquals("ordinary rule", part.readText())
        assertFalse(File(tmp.root, ".aharou").exists())
    }

    @Test
    fun unreadableFragmentListDoesNotMeanEmpty() = runBlocking {
        val main = tmp.newFile("rules.md").apply { writeText("original") }
        tmp.newFile("rules.d")
        val result = curator().curate(tmp.root)
        assertFalse(result.changed)
        assertNotNull(result.error)
        assertEquals("original", main.readText())
        coVerify(exactly = 0) { factory.create(any()) }
    }

    @Test
    fun preservesFallbackPriorityAndBacksUpOriginalBytes() = runBlocking {
        val main = tmp.newFile("CLAUDE.md").apply { writeText("original\r\n") }
        val lower = tmp.newFile("rules.md").apply { writeText("lower") }
        val folder = tmp.newFolder("rules.d")
        val part = File(folder, "part.md").apply { writeText("part  \r\n") }
        val result = curator().curate(tmp.root)
        assertTrue(result.changed)
        val backup = File(requireNotNull(result.backupDir))
        assertArrayEquals("original\r\n".toByteArray(), File(backup, "CLAUDE.md").readBytes())
        assertArrayEquals("part  \r\n".toByteArray(), File(backup, "rules.d/part.md").readBytes())
        assertEquals("updated\n", main.readText())
        assertEquals("lower", lower.readText())
        assertFalse(File(tmp.root, "AGENTS.md").exists())
        assertFalse(part.exists())
        assertEquals("merged\npart\n", File(folder, "new.md").readText())
    }

    @Test
    fun failedBackupLeavesAllFilesInPlace() = runBlocking {
        val main = tmp.newFile("AGENTS.md").apply { writeText("main") }
        val part = File(tmp.newFolder("rules.d"), "part.md").apply { writeText("part") }
        tmp.newFile(".aharou")
        val result = curator().curate(tmp.root)
        assertFalse(result.changed)
        assertEquals("备份失败，未改动", result.error)
        assertEquals("main", main.readText())
        assertEquals("part", part.readText())
    }

    @Test
    fun blockedDestinationRestoresMainAfterPartialWrite() = runBlocking {
        val main = tmp.newFile("AGENTS.md").apply { writeText("original\r\n") }
        val folder = tmp.newFolder("rules.d")
        val part = File(folder, "part.md").apply { writeText("part") }
        val blocker = File(folder, "new.md").apply { mkdir() }
        val result = curator().curate(tmp.root)
        assertFalse(result.changed)
        assertNotNull(result.error)
        assertEquals("original\r\n", main.readText())
        assertEquals("part", part.readText())
        assertTrue(blocker.isDirectory)
        assertEquals(setOf(part, blocker), folder.listFiles()!!.toSet())
    }
}
