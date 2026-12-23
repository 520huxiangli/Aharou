package com.aharou.feature.agent.domain.rule

import android.content.Context
import com.aharou.core.config.ConfigError
import com.aharou.core.config.ConfigField
import com.aharou.core.config.ConfigRegistry
import com.aharou.core.config.ConfigValue
import com.aharou.feature.agent.data.ConfigRuleFields
import com.aharou.feature.agent.data.RuleConfigField
import com.aharou.feature.agent.domain.container.ContainerInstaller
import com.aharou.feature.agent.domain.prompt.RuleBudget
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class RuleFileRepositoryTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun lateCompletionCannotUnregisterReplacementBeforeDelete() = runTest {
        val calls = mutableListOf<File>()
        val queue = RuleCurateQueue(this) { dir ->
            calls.add(dir)
            withContext(NonCancellable) { delay(100) }
        }
        val dir = tmp.newFolder("project")
        val other = tmp.newFolder("other")
        queue.mutate(dir, true) { Unit }
        advanceTimeBy(30_000)
        assertTrue(calls.isEmpty())
        runCurrent()
        assertEquals(listOf(dir.canonicalFile), calls)
        queue.mutate(File(dir, "."), true) { Unit }
        queue.mutate(other, true) { Unit }
        advanceTimeBy(101)
        queue.mutate(dir, false) { Unit }
        advanceUntilIdle()
        assertEquals(listOf(dir.canonicalFile, other.canonicalFile), calls)
    }

    @Test
    fun repeatedSavesAndRenameDebounceFromLastMutation() = runTest {
        var calls = 0
        val queue = RuleCurateQueue(this) { calls++ }
        repeat(3) {
            queue.mutate(tmp.root, true) { Unit }
            advanceTimeBy(29_999)
        }
        assertEquals(0, calls)
        advanceUntilIdle()
        assertEquals(1, calls)
    }

    @Test
    fun renameRefusesExistingTargetAndKeepsNewContentOnSuccess() {
        val repo = RuleFileRepository(mockk(), mockk())
        val folder = tmp.newFolder("rules.d")
        val source = File(folder, "old.md").apply { writeText("old") }
        val conflict = File(folder, "existing.md").apply { writeText("external") }
        assertThrows(IOException::class.java) {
            repo.saveFragment(tmp.root, conflict.name, "edit", source.name)
        }
        assertEquals("old", source.readText())
        assertEquals("external", conflict.readText())
        repo.saveFragment(tmp.root, "new.md", "edit", source.name)
        assertFalse(source.exists())
        assertEquals("edit", repo.readFragment(tmp.root, "new.md"))
        assertTrue(repo.deleteFragment(tmp.root, "new.md"))
        assertEquals(listOf(conflict), folder.listFiles()!!.toList())
    }

    @Test
    fun staleEditBaseCannotOverwriteExternalChangeOrDelete() {
        val repo = RuleFileRepository(mockk(), mockk())
        val main = tmp.newFile("AGENTS.md").apply { writeText("original") }
        val base = repo.editBase(tmp.root, true, main.name)
        main.writeText("external")
        assertThrows(RuleFileRepository.Conflict::class.java) {
            repo.commitEdit(base, main.name, "stale", delete = false)
        }
        assertThrows(RuleFileRepository.Conflict::class.java) {
            repo.commitEdit(base, main.name, "", delete = true)
        }
        assertEquals("external", main.readText())
    }

    @Test
    fun fragmentNamesAreValidatedAtRepositoryBoundary() {
        val repo = RuleFileRepository(mockk(), mockk())
        assertThrows(IllegalArgumentException::class.java) {
            repo.saveFragment(tmp.root, "../escape.md", "outside")
        }
        assertFalse(File(tmp.root, "escape.md").exists())
    }

    @Test
    fun createRejectsDuplicateAndRequiresExplicitSourceForReplacement() {
        val repo = RuleFileRepository(mockk(), mockk())
        val file = File(tmp.newFolder("rules.d"), "same.md").apply { writeText("original") }
        assertThrows(java.nio.file.FileAlreadyExistsException::class.java) {
            repo.saveFragment(tmp.root, file.name, "duplicate")
        }
        assertEquals("original", file.readText())
        repo.saveFragment(tmp.root, file.name, "edited", previousName = file.name)
        assertEquals("edited", file.readText())
        assertTrue(repo.deleteFragment(tmp.root, file.name))
        assertThrows(RuleFileRepository.Conflict::class.java) {
            repo.saveFragment(tmp.root, file.name, "resurrected", previousName = file.name)
        }
        assertFalse(file.exists())
    }

    @Test
    fun missingWorkspaceAndInvalidOrShadowedMainNameCannotOpenOrWrite() {
        val repo = RuleFileRepository(mockk(), mockk())
        assertEquals(null, repo.readProject("  ", forEditor = true))
        assertThrows(IllegalArgumentException::class.java) { repo.saveProject("", "rule") }
        assertThrows(IllegalArgumentException::class.java) { repo.editBase(tmp.root, true, "../outside.md") }
        tmp.newFile("AGENTS.md")
        tmp.newFile("CLAUDE.md")
        assertThrows(RuleFileRepository.Conflict::class.java) { repo.editBase(tmp.root, true, "CLAUDE.md") }
    }

    @Test
    fun configKeepsWriteLimitsIndependentOfInjectionBudget() {
        val fields = mutableListOf<ConfigField>()
        val registry = mockk<ConfigRegistry>()
        every { registry.register(capture(fields)) } returns Unit
        ConfigRuleFields(mockk(), mockk()).registerInto(registry)
        val global = fields.single { it.path == "rules.global" }
        val project = fields.single { it.path == "rules.project" }
        global.valueSchema.validate(ConfigValue.Str("字".repeat(32_000)))
        assertThrows(ConfigError.InvalidValue::class.java) {
            global.write(ConfigValue.Str("字".repeat(32_001)))
        }
        project.valueSchema.validate(ConfigValue.Str("x".repeat(RuleBudget.TOTAL_CHARS)))
        assertThrows(ConfigError.InvalidValue::class.java) {
            project.write(ConfigValue.Str("x".repeat(RuleBudget.TOTAL_CHARS + 1)))
        }
    }

    @Test
    fun configReportsRemainingProjectBudgetAfterGlobalFragmentsAndTruncationWithoutClippingFiles() {
        val globalDir = tmp.newFolder("global")
        val projectDir = tmp.newFolder("project")
        val installer = mockk<ContainerInstaller>()
        every { installer.aharouDir } returns globalDir
        val workspace = mockk<WorkspaceRepository>()
        every { workspace.currentPath() } returns projectDir.path
        val fields = mutableListOf<ConfigField>()
        val registry = mockk<ConfigRegistry>()
        every { registry.register(capture(fields)) } returns Unit
        ConfigRuleFields(RuleFileRepository(installer, mockk()), workspace).registerInto(registry)
        val global = fields.single { it.path == "rules.global" } as RuleConfigField
        val project = fields.single { it.path == "rules.project" } as RuleConfigField
        File(globalDir, "CLAUDE.md").writeText("old")
        File(globalDir, "rules.md").writeText("ignored")
        val fragments = File(globalDir, "rules.d").apply { mkdir() }
        File(fragments, "20.md").writeText(" z ")
        File(fragments, "10.md").writeText(" y ")
        global.write(ConfigValue.Str(" x "))
        val expected = "项目规则 (来自 ~/.aharou/CLAUDE.md + 2 个片段，务必遵守):\nx\n\ny\n\nz"
        val rendered = RuleBudget.render(RuleBudget.resolve(globalDir), RuleBudget.resolve(projectDir))
        assertEquals(expected, rendered.global.text)
        assertTrue(global.budgetNotice().contains("项目 可用 ${RuleBudget.TOTAL_CHARS - expected.length} 字符"))
        val longGlobal = "```\n" + "a".repeat(RuleBudget.LAYER_CHARS)
        val longProject = "b".repeat(RuleBudget.TOTAL_CHARS)
        global.write(ConfigValue.Str(longGlobal))
        project.write(ConfigValue.Str(longProject))
        val globalRendered = expected.substringBefore('\n') + "\n" + RuleBudget.truncateByLines(longGlobal, RuleBudget.LAYER_CHARS)
        val notice = project.budgetNotice()
        assertTrue(notice.contains("全局 可用 ${RuleBudget.LAYER_CHARS} 字符"))
        assertTrue(notice.contains("项目 可用 ${RuleBudget.TOTAL_CHARS - globalRendered.length} 字符"))
        assertTrue(notice.contains("超出 ${globalRendered.length} 字符，注入将截断"))
        assertEquals(longGlobal, File(globalDir, "CLAUDE.md").readText())
        assertEquals(longProject, File(projectDir, "AGENTS.md").readText())
        every { workspace.currentPath() } throws IOException("unavailable")
        assertTrue(global.budgetNotice().contains("暂时无法核算"))
    }

    @Test
    fun oversizedRuleCannotBeReadAsEmptyOrOverwrittenByConfig() {
        val repo = RuleFileRepository(mockk(), mockk())
        val file = tmp.newFile("AGENTS.md")
        val oversize = RuleFiles.EDIT_BYTES + 1L
        java.io.RandomAccessFile(file, "rw").use { it.setLength(oversize) }
        assertEquals(oversize, repo.readProject(tmp.root.path, true)!!.tooLargeBytes)
        assertThrows(RuleFiles.TooLarge::class.java) { repo.readProject(tmp.root.path) }
        assertThrows(RuleFiles.TooLarge::class.java) { repo.saveProject(tmp.root.path, "empty") }
        assertEquals(oversize, file.length())
    }

    @Test
    fun deletionConflictRollsBackEarlierWritesAndDeletes() {
        val main = tmp.newFile("AGENTS.md").apply { writeText("old") }
        val first = tmp.newFile("a.md").apply { writeText("first") }
        val second = tmp.newFile("b.md").apply { writeText("second") }
        val created = File(tmp.root, "new.md")
        val before = listOf(main, first, second).associateWith { it.readBytes() }
        second.writeText("external")
        assertThrows(IOException::class.java) {
            RuleFiles.applyChanges(before, mapOf(main to "edited".toByteArray(), created to "new".toByteArray()))
        }
        assertEquals("old", main.readText())
        assertEquals("first", first.readText())
        assertEquals("external", second.readText())
        assertFalse(created.exists())
    }

    @Test
    fun numericRuleUsesItsOwnDisableMarkerAndDoesNotAliasPaddedName() {
        val context = mockk<Context>()
        every { context.assets.list("rules") } returns emptyArray<String>()
        val installer = mockk<ContainerInstaller>()
        every { installer.aharouDir } returns tmp.root
        val repo = RuleRepository(context, installer)
        assertTrue(repo.createRule("7", "first"))
        assertTrue(repo.createRule("07", "second"))
        assertTrue(repo.setEnabled("7", false))
        assertEquals(listOf("07"), repo.listRules().map { it.name })
        assertFalse(repo.listAllRules(forEditor = true).single { it.name == "7" }.enabled)
        assertEquals(null, repo.loadText("7"))
        assertEquals("second", repo.loadText("07"))
        assertTrue(repo.setEnabled("7", true))
        assertEquals("first", repo.loadText("7"))
    }

    @Test
    fun namedRuleCreationRejectsInvalidAndExistingNamesWithoutClobbering() {
        val context = mockk<Context>()
        every { context.assets.list("rules") } returns emptyArray<String>()
        val installer = mockk<ContainerInstaller>()
        every { installer.aharouDir } returns tmp.root
        val repo = RuleRepository(context, installer)
        assertFalse(repo.createRule("../escape", "unsafe"))
        assertTrue(repo.createRule("valid", "original"))
        assertFalse(repo.createRule("valid", "second"))
        assertEquals("original", repo.loadText("valid"))
        assertFalse(File(tmp.root, "escape.md").exists())
    }

    @Test
    fun renameLegacyFragmentRollsBackIfWorkspaceChangesAfterPublish() {
        val repo = RuleFileRepository(mockk(), mockk())
        val folder = tmp.newFolder("rules.d")
        val original = File(folder, "旧 规则.md").apply { writeText("original") }
        val base = repo.editBase(tmp.root, false, original.name)
        val target = File(folder, "new.md")
        assertThrows(RuleFileRepository.Conflict::class.java) {
            repo.commitEdit(base, target.name, "edited") {
                if (target.exists()) throw RuleFileRepository.Conflict()
            }
        }
        assertEquals("original", original.readText())
        assertFalse(target.exists())
        val renamed = repo.commitEdit(base, target.name, "edited")
        assertEquals("edited", target.readText())
        assertFalse(original.exists())
        repo.commitEdit(renamed, target.name, "", delete = true)
        assertFalse(target.exists())
    }

    @Test
    fun failedBeforePublishDoesNotExposePartialNewFile() {
        val target = File(tmp.root, "rules.d/new.md")
        val bytes = "complete rule".toByteArray()
        assertThrows(IOException::class.java) {
            RuleFiles.applyChanges(emptyMap(), mapOf(target to bytes), beforePublish = {
                assertFalse(target.exists())
                throw IOException("workspace changed")
            })
        }
        assertFalse(target.exists())
    }

    @Test
    fun newlyCreatedRuleIsVisibleOnlyAfterItsCompleteContentIsWritten() {
        val target = File(tmp.root, "rules.d/new.md")
        val content = "complete rule"
        RuleFiles.applyChanges(emptyMap(), mapOf(target to content.toByteArray()), beforePublish = {
            assertFalse(target.exists())
            assertEquals(content, target.parentFile!!.listFiles()!!.single().readText())
        })
        assertEquals(content, target.readText())
        assertEquals(listOf(target), target.parentFile!!.listFiles()!!.toList())
    }

    @Test
    fun backupPublishesOnlyCompleteOriginalSnapshot() {
        val source = tmp.newFile("AGENTS.md").apply { writeText("complete original") }
        val fragment = File(tmp.newFolder("rules.d"), "15.md").apply { writeText("part") }
        val snapshot = RuleFiles.snapshot(tmp.root)
        val backup = RuleFiles.backup(tmp.root, snapshot)
        assertEquals(backup, RuleFiles.backup(tmp.root, snapshot))
        assertEquals("part", File(backup, fragment.relativeTo(tmp.root).path).readText())
        assertEquals("complete original", File(backup, source.name).readText())
        assertTrue(backup.isDirectory)
        assertTrue(backup.parentFile!!.listFiles().orEmpty().none { it.name.startsWith(".rules-staging-") })
    }

    @Test
    fun backupSharesOnlyUnchangedReadOnlyContentAndKeepsOldVersionsRestorable() {
        val main = tmp.newFile("AGENTS.md").apply { writeText("main") }
        val fragments = tmp.newFolder("rules.d")
        val stable = File(fragments, "stable.md").apply { writeText("stable") }
        val changing = File(fragments, "part.md").apply { writeText("Aa") }
        val first = RuleFiles.backup(tmp.root, RuleFiles.snapshot(tmp.root))
        changing.writeText("BB")
        val second = RuleFiles.backup(tmp.root, RuleFiles.snapshot(tmp.root))
        assertFalse(Files.isSameFile(main.toPath(), File(first, main.name).toPath()))
        for (path in listOf(main.name, "rules.d/stable.md")) {
            assertTrue(Files.isSameFile(File(first, path).toPath(), File(second, path).toPath()))
        }
        val one = File(first, "rules.d/part.md")
        val two = File(second, "rules.d/part.md")
        assertFalse(Files.isSameFile(one.toPath(), two.toPath()))
        assertEquals("Aa", one.readText())
        assertEquals("BB", two.readText())
        stable.writeText("changed")
        changing.writeText("Aa")
        val third = RuleFiles.backup(tmp.root, RuleFiles.snapshot(tmp.root))
        assertTrue(Files.isSameFile(one.toPath(), File(third, "rules.d/part.md").toPath()))
        assertEquals("stable", File(first, "rules.d/stable.md").readText())
        assertEquals("changed", File(third, "rules.d/stable.md").readText())
        assertEquals(3, first.parentFile!!.listFiles()!!.size)
    }

    @Test
    fun backupDoesNotShareWritableLegacyFiles() {
        val main = tmp.newFile("AGENTS.md").apply { writeText("shared text") }
        val old = tmp.newFolder(".aharou", "rules-backup", "1")
        val legacy = File(old, main.name).apply { writeText(main.readText()) }
        File(tmp.newFolder("rules.d"), "new.md").writeText("new")
        val copy = File(RuleFiles.backup(tmp.root, RuleFiles.snapshot(tmp.root)), main.name)
        assertFalse(Files.isSameFile(legacy.toPath(), copy.toPath()))
        legacy.writeText("changed independently")
        assertEquals("shared text", copy.readText())
    }

    @Test
    fun globalBackupAvoidsNestedConfigDirectoryAndLeavesLegacySnapshotsUntouched() {
        val main = tmp.newFile("AGENTS.md").apply { writeText("old") }
        val legacy = RuleFiles.backup(tmp.root, RuleFiles.snapshot(tmp.root))
        main.writeText("new")
        val backup = RuleFiles.backup(tmp.root, RuleFiles.snapshot(tmp.root), global = true)
        assertEquals(File(tmp.root, "rules-backup"), backup.parentFile)
        assertEquals("old", File(legacy, main.name).readText())
        assertEquals("new", File(backup, main.name).readText())
    }

    @Test
    fun rollbackSkipsUserEditsButContinuesRestoringOtherFiles() {
        val main = tmp.newFile("AGENTS.md").apply { writeText("original") }
        val part = tmp.newFile("a.md").apply { writeText("first") }
        val removed = tmp.newFile("b.md").apply { writeText("second") }
        val before = listOf(main, part, removed).associateWith { it.readBytes() }
        val after = mapOf(main to "updated".toByteArray(), part to "merged".toByteArray())
        assertThrows(IOException::class.java) {
            RuleFiles.applyChanges(before, after) {
                part.writeText("user edit")
                removed.writeText("user recreated")
                throw IOException("commit failed")
            }
        }
        assertEquals("original", main.readText())
        assertEquals("user edit", part.readText())
        assertEquals("user recreated", removed.readText())
    }
}
