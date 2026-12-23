package com.aharou.feature.agent.domain.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MemoryParserTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun format_and_parse_roundtrip() {
        val name = "user_preference"
        val description = "User prefers dark mode and concise answers"
        val content = "# User Preferences\n- Dark mode: true\n- Conciseness: high"

        val formatted = MemoryParser.format(name, description, content)
        val file = tempFolder.newFile("user_preference.md")
        file.writeText(formatted)

        val memory = MemoryParser.parse(file, MemoryScope.GLOBAL)
        assertTrue(memory != null)
        assertEquals("user_preference", memory?.name)
        assertEquals("User prefers dark mode and concise answers", memory?.description)
        assertEquals(MemoryScope.GLOBAL, memory?.scope)
        assertEquals(content.trim(), memory?.content)
    }

    @Test
    fun format_escapesSpecialCharactersInYaml() {
        val name = "special:key#name"
        val description = "Description with \"quotes\" and : colons"
        val content = "Memory body"

        val formatted = MemoryParser.format(name, description, content)
        val file = tempFolder.newFile("special.md")
        file.writeText(formatted)

        val memory = MemoryParser.parse(file, MemoryScope.PROJECT)
        assertTrue(memory != null)
        assertEquals("special:key#name", memory?.name)
        assertEquals("Description with \"quotes\" and : colons", memory?.description)
        assertEquals("Memory body", memory?.content)
    }

    @Test
    fun format_then_parse_keeps_pending_flag() {
        val formatted = MemoryParser.format(
            name = "demo",
            description = "一句摘要",
            content = "正文内容",
            type = MemoryType.FACT,
            keywords = listOf("alpha", "beta"),
            pending = true
        )
        val file = tempFolder.newFile("pending.md")
        file.writeText(formatted)

        val memory = MemoryParser.parse(file, MemoryScope.GLOBAL)
        assertNotNull(memory)
        assertTrue(memory!!.pending)
        assertEquals("demo", memory.name)
        assertEquals("正文内容", memory.content)
    }

    @Test
    fun parse_preserves_governance_markers_when_description_is_truncated() {
        val file = tempFolder.newFile("marked.md")
        val description = "x".repeat(500) + DEMOTED_DESCRIPTION_LABEL
        file.writeText(MemoryParser.format("marked", description, "body", MemoryType.WORKFLOW, pending = true))
        val memory = MemoryParser.parse(file, MemoryScope.GLOBAL)
        assertNotNull(memory)
        assertTrue(memory!!.description.endsWith(DEMOTED_DESCRIPTION_LABEL))
        assertTrue(memory.pending)
    }

    @Test
    fun parse_demotion_is_idempotent_and_does_not_promote_quoted_labels() {
        val file = tempFolder.newFile("workflow.md")
        val marked = "summary$DEMOTED_DESCRIPTION_LABEL"
        for (description in listOf(marked, marked + DEMOTED_DESCRIPTION_LABEL, "$marked is quoted")) {
            file.writeText(MemoryParser.format("workflow", description, "body", MemoryType.WORKFLOW))
            val parsed = requireNotNull(MemoryParser.parse(file, MemoryScope.GLOBAL))
            assertEquals(if (description.endsWith("quoted")) description else marked, parsed.description)
        }
    }

    @Test
    fun parse_limits_long_descriptions_without_losing_either_marker() {
        val file = tempFolder.newFile("sync.md")
        for (side in MemoryConflictSide.entries) {
            val marker = side.marker("2026-12-22")
            val description = "x".repeat(800) + DEMOTED_DESCRIPTION_LABEL + " $marker"
            file.writeText(MemoryParser.format("sync", description, "body", MemoryType.WORKFLOW, pending = true))
            val memory = requireNotNull(MemoryParser.parse(file, MemoryScope.PROJECT))
            assertEquals(500, memory.description.length)
            assertTrue(memory.description.endsWith("$DEMOTED_DESCRIPTION_LABEL $marker"))
            assertEquals(side, MemoryConflictSide.fromDescription(memory.description))
        }
    }

    @Test
    fun parse_defaults_pending_to_false_when_absent() {
        val file = tempFolder.newFile("plain.md")
        file.writeText(MemoryParser.format("plain", "摘要", "正文"))

        val memory = MemoryParser.parse(file, MemoryScope.GLOBAL)
        assertNotNull(memory)
        assertFalse(memory!!.pending)
    }

    @Test
    fun sanitizeName_turns_path_separators_into_flat_name() {
        assertEquals("a-b", MemorySource.sanitizeName("a/b"))
        assertFalse(MemorySource.sanitizeName("../escape").contains('/'))
    }
}
