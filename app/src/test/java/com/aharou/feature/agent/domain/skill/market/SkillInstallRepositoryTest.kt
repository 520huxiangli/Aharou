package com.aharou.feature.agent.domain.skill.market

import com.aharou.feature.agent.domain.skill.SkillScope.GLOBAL
import com.aharou.feature.agent.domain.skill.SkillScope.PROJECT
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillInstallRepositoryTest {
    private val skill = MarketSkill(
        sourceId = "adhoc", repo = "example/catalog", branch = "main", isDirectory = true,
        dir = "docs/pdf", name = "PDF", description = "", version = "1.2.0"
    )
    private val global = SkillInstallRoot(GLOBAL, "local", "")
    private val project = SkillInstallRoot(PROJECT, "local", "/one")
    private val other = project.copy(workspace = "/two")
    private val remote = project.copy(environment = "ssh:another")
    private val names = setOf("pdf")
    private val data = SkillInstallData().withImported(project, skill, listOf("pdf"), 1)

    @Test
    fun installRequiresNameAndExactOrigin() {
        val snapshot = data.snapshot(mapOf(project to names))
        assertEquals("1.2.0", snapshot.record(skill.copy(name = "pdf"), PROJECT)?.version)
        listOf(
            skill.copy(sourceId = "another"), skill.copy(host = "gitlab"), skill.copy(repo = "another/catalog"),
            skill.copy(branch = "next"), skill.copy(dir = "other/pdf"), skill.copy(name = "doc"),
            skill.copy(needsLocate = true), skill.copy(isDirectory = false)
        ).forEach { assertNull(snapshot.record(it, PROJECT)) }
    }

    @Test
    fun absentOrFailedScansNeverEraseOtherWorkspacesOrTheOriginal() {
        val stored = data.withImported(global, skill.copy(version = "2"), listOf("PDF"), 2)
            .withImported(remote, skill.copy(version = "3"), listOf("pdf"), 3)
        assertTrue(stored.snapshot(mapOf(project to emptySet())).effective().isEmpty())
        val local = stored.snapshot(mapOf(project to names, global to names))
        assertEquals("1.2.0", local.record(skill, PROJECT)?.version)
        assertEquals("2", local.record(skill, GLOBAL)?.version)
        assertEquals("1.2.0", local.effective()["pdf"]?.version)
        assertNull(stored.snapshot(mapOf(other to names)).record(skill, PROJECT))
        assertEquals("3", stored.snapshot(mapOf(remote to names)).record(skill, PROJECT)?.version)
        val removed = stored.without(project, names)
        val after = removed.snapshot(mapOf(project to names, global to names))
        assertNull(after.record(skill, PROJECT))
        assertNull(after.effective()["pdf"])
        assertEquals("2", after.record(skill, GLOBAL)?.version)
        assertEquals("3", removed.snapshot(mapOf(remote to names)).record(skill, PROJECT)?.version)
    }

    @Test
    fun oldRecordsSurviveRoundtripWithoutAssigningAnUnknownOrigin() {
        val old = Json.decodeFromString<SkillInstallData>(
            """{"installed":{"pdf":{"source":"adhoc","version":"1","installedAt":42}}}"""
        )
        assertNull(old.snapshot(mapOf(project to names)).record(skill, PROJECT))
        val updated = old.withImported(other, skill, listOf("PDF"), 11)
        val restored = Json.decodeFromString<SkillInstallData>(Json.encodeToString(updated))
        assertEquals(old.installed, restored.installed)
        assertEquals(updated, restored)
    }

    @Test
    fun partialArchiveDoesNotUpgradeFailedPrimaryOrInventSecondaryVersion() {
        val partial = data.withImported(project, skill.copy(version = "9"), listOf("extra"), 2)
        val snapshot = partial.snapshot(mapOf(project to setOf("pdf", "extra")))
        assertEquals("1.2.0", snapshot.record(skill, PROJECT)?.version)
        assertEquals("", snapshot.record(skill.copy(name = "extra"), PROJECT)?.version)
    }

    @Test
    fun explicitOverwriteAndMoveReplaceOnlySpecifiedTarget() {
        val replacement = skill.copy(repo = "another/catalog", version = "1")
        val replaced = data.withImported(project, replacement, listOf("PDF"), 2)
        val here = replaced.snapshot(mapOf(project to names))
        assertNull(here.record(skill, PROJECT))
        assertEquals("1", here.record(replacement, PROJECT)?.version)
        val moved = replaced.moved(project, global, "PDF").snapshot(mapOf(project to names, global to names))
        assertNull(moved.record(replacement, PROJECT))
        assertEquals("1", moved.record(replacement, GLOBAL)?.version)
    }

    @Test
    fun upgradeRequiresComparableStrictlyNewerVersion() {
        val installed = SkillInstallRecord(version = "v1.9")
        assertTrue(installed.hasUpdate("1.10.0"))
        assertTrue(SkillInstallRecord(version = "1.2.3-rc.1").hasUpdate("1.2.3"))
        listOf("1.8", "1.9.0", "1.9.0+build", "1.9.0-rc.1", "latest", "", "vV2", "1.9.x").forEach {
            assertFalse(it, installed.hasUpdate(it))
        }
        assertFalse(SkillInstallRecord(version = "unknown").hasUpdate("10"))
    }

    @Test
    fun sameSourceIdWithChangedRepositoryDoesNotReuseListingOrTranslation() {
        val source = SkillMarketSourceDef(repo = skill.repo, path = "docs")
        val key = marketCacheKey("same", source, "zh")
        assertNotEquals(key, marketCacheKey("same", source.copy(repo = "a/b"), "zh"))
        assertNotEquals(key, marketCacheKey("same", source.copy(path = "elsewhere"), "zh"))
        assertNotEquals(key, marketCacheKey("same", source.copy(branch = "next"), "zh"))
        assertEquals("example/catalog@docs/pdf", skill.translationKey())
        assertNotEquals(skill.translationKey(), skill.copy(host = "gitee").translationKey())
        assertNotEquals(skill.translationKey(), skill.copy(branch = "next").translationKey())
        assertNotEquals(skill.translationKey(), skill.copy(name = "other").translationKey())
    }
}
